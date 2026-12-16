#!/usr/bin/env python3
"""Offline contract tests for a proposed collection revision. No network or Jellyfin dependencies."""

from dataclasses import astuple, dataclass, replace
from hashlib import sha256
from json import dumps
from threading import Lock
import unittest


@dataclass(frozen=True)
class Query:
    server: str
    viewer: str  # Authenticated principal supplied by the host.
    collection: str
    order: str = "premiere"


@dataclass(frozen=True)
class Access:
    ceiling: int
    blocked: tuple[str, ...] = ()


@dataclass(frozen=True)
class Title:
    id: str
    kind: str
    premiere: int
    rating: int = 0
    tag: str = ""


@dataclass(frozen=True)
class Reply:
    status: str
    revision: str | None = None
    counts: tuple[int, int, int] | None = None  # All, movies, series
    titles: tuple[Title, ...] = ()


@dataclass(frozen=True)
class Build:
    query: Query
    access: Access
    source: tuple[Title, ...]

    def snapshot(self) -> Reply:
        # Synthetic sort names are the IDs. Substitute the host's exact visibility and collation here.
        visible = (t for t in self.source if t.kind in ("Movie", "Series") and
                   t.rating <= self.access.ceiling and t.tag not in self.access.blocked)
        order = {"premiere": lambda t: (-t.premiere, t.id), "name": lambda t: t.id}
        titles = tuple(sorted(visible, key=order[self.query.order]))
        movies = sum(t.kind == "Movie" for t in titles)
        data = ("typed-v1", astuple(self.query), astuple(self.access), [astuple(t) for t in titles])
        revision = sha256(dumps(data, separators=(",", ":")).encode()).hexdigest()
        return Reply("full", revision, (len(titles), movies, len(titles) - movies), titles)


class Index:
    """Mutations and lookups serialize. Sorting and hashing run outside the critical section."""

    def __init__(self):
        self.lock = Lock()
        self.grants = {}
        self.sources = {}
        self.slots: dict[Query, Build | Reply] = {}
        self.available = True

    def _invalidate(self, affected):
        # Dropping pending builds also prevents stale publication after a revoke/regrant.
        for q in list(self.slots):
            if affected(q):
                del self.slots[q]

    def edit(self, server, collection, titles):
        with self.lock:
            self._invalidate(lambda q: (q.server, q.collection) == (server, collection))
            self.sources[server, collection] = tuple(titles)

    def grant(self, server, viewer, collection, access: Access | None):
        with self.lock:
            key = server, viewer, collection
            self._invalidate(lambda q: (q.server, q.viewer, q.collection) == key)
            self.grants[key] = access

    def begin(self, q: Query) -> Build:
        """Called by a mutation worker for each affected projection, never by a read."""
        with self.lock:
            access = self.grants.get((q.server, q.viewer, q.collection))
            if access is None:
                raise PermissionError
            job = Build(q, access, self.sources[q.server, q.collection])
            self.slots[q] = job
            return job

    def publish(self, job: Build) -> bool:
        result = job.snapshot()
        with self.lock:
            if self.slots.get(job.query) is not job:
                return False
            self.slots[job.query] = result
            return True

    def read(self, q: Query, revision=None, *, bulk=False) -> Reply:
        with self.lock:
            if self.grants.get((q.server, q.viewer, q.collection)) is None:
                return Reply("denied")
            if not self.available:
                return Reply("unavailable")
            current = self.slots.get(q)
            if not isinstance(current, Reply):
                return Reply("rebuilding")
            if bulk:
                return current if revision == current.revision else Reply("obsolete")
            if revision == current.revision:
                return Reply("match", revision)
            return replace(current, status="changed", titles=current.titles[:2])


class Screen:
    """Model delivery after a profile switch, a newer open, or a known invalidation."""
    def __init__(self):
        self.pending = None
        self.shown = None

    def open(self, query, cached=None):
        self.pending = (query, object())
        self.cached = cached
        self.shown = None
        return self.pending

    def deliver(self, request, reply):
        if self.pending is not request:
            return
        if self.shown is None and reply.status == "changed":
            self.shown = reply
            return
        if self.shown is None and reply.status == "match":
            if self.cached and self.cached.status == "full" and self.cached.revision == reply.revision:
                self.shown = self.cached
        elif self.shown and reply.status == "full" and self.shown.revision == reply.revision:
            self.shown = reply
        else:
            self.shown = None
        self.pending = None


class RevisionTest(unittest.TestCase):
    def setUp(self):
        self.index = Index()
        self.q = Query("local", "viewer", "catalog")
        self.items = (Title("A", "Movie", 1, tag="blue"), Title("B", "Series", 3),
                      Title("C", "Movie", 2, 16, "red"), Title("D", "Episode", 4))
        self.index.grant("local", "viewer", "catalog", Access(18))
        self.original = self.edit(self.items)

    def build(self, q):
        self.assertTrue(self.index.publish(self.index.begin(q)))
        return self.index.read(q)

    def edit(self, items):
        self.index.edit("local", "catalog", items)
        return self.build(self.q)

    def test_open_and_bulk(self):
        first = self.original
        self.assertEqual(first.status, "changed")
        self.assertEqual(first.counts, (3, 2, 1))
        self.assertEqual(first.titles, (self.items[1], self.items[2]))
        full = self.index.read(self.q, first.revision, bulk=True)
        self.assertEqual(full, replace(first, status="full", titles=first.titles + self.items[:1]))
        # A match never asks for the source, builds a new projection, or ships rows.
        self.index.sources.clear()
        for _ in range(10):
            self.assertEqual(self.index.read(self.q, first.revision), Reply("match", first.revision))

    def test_add_remove_swap_and_reorder(self):
        extra = Title("X", "Movie", 0)
        added = self.edit(self.items + (extra,))
        self.assertEqual(added.counts, (4, 3, 1))
        self.assertNotEqual(added.revision, self.original.revision)
        self.assertEqual(self.edit(self.items), self.original)
        swapped = self.edit((extra,) + self.items[1:])
        self.assertEqual(swapped.counts, self.original.counts)
        self.assertEqual(swapped.titles, self.original.titles)
        self.assertNotEqual(swapped.revision, self.original.revision)
        self.assertEqual(self.index.read(self.q, self.original.revision).status, "changed")
        self.assertEqual(self.index.read(self.q, self.original.revision, bulk=True), Reply("obsolete"))
        reordered = self.edit((replace(extra, premiere=5),) + self.items[1:])
        self.assertNotEqual(reordered.revision, swapped.revision)
        self.assertEqual(reordered.titles[0].id, "X")
        self.assertEqual(self.edit(()).counts, (0, 0, 0))

    def test_scope_and_visibility(self):
        for q in (replace(self.q, server="other"), replace(self.q, viewer="other"),
                  replace(self.q, collection="other"), replace(self.q, order="name")):
            if q.order == "premiere":
                self.index.edit(q.server, q.collection, self.items)
                self.index.grant(q.server, q.viewer, q.collection, Access(18))
            self.assertNotEqual(self.build(q).revision, self.original.revision)
        self.index.grant("local", "viewer", "catalog", Access(17))
        self.assertNotEqual(self.build(self.q).revision, self.original.revision)
        self.index.grant("local", "viewer", "catalog", Access(12))
        restricted = self.build(self.q)
        self.assertEqual(restricted.counts, (2, 1, 1))
        self.assertEqual(restricted.titles, (self.items[1], self.items[0]))
        self.index.grant("local", "viewer", "catalog", Access(18, ("red",)))
        red_blocked = self.build(self.q)
        self.index.grant("local", "viewer", "catalog", Access(18, ("blue",)))
        blue_blocked = self.build(self.q)
        self.assertEqual(blue_blocked.counts, red_blocked.counts)
        self.assertNotEqual(blue_blocked.revision, red_blocked.revision)
        self.assertEqual(blue_blocked.titles, (self.items[1], self.items[2]))

    def test_invalidation_and_late_writers(self):
        late = self.index.begin(self.q)
        self.index.edit("local", "catalog", self.items[:1])
        self.assertFalse(self.index.publish(late))
        self.assertEqual(self.index.read(self.q, self.original.revision), Reply("rebuilding"))
        self.assertEqual(self.index.read(self.q, self.original.revision, bulk=True), Reply("rebuilding"))
        old = self.index.begin(self.q)
        self.index.grant("local", "viewer", "catalog", None)
        self.assertEqual(self.index.read(self.q, self.original.revision), Reply("denied"))
        self.index.grant("local", "viewer", "catalog", Access(18))
        new = self.index.begin(self.q)
        self.assertFalse(self.index.publish(old))
        self.assertTrue(self.index.publish(new))
        self.assertFalse(self.index.publish(new))
        self.index.available = False
        self.assertEqual(self.index.read(self.q, self.original.revision), Reply("unavailable"))

    def test_cached_match_and_mismatched_bulk(self):
        screen = Screen()
        saved = self.index.read(self.q, self.original.revision, bulk=True)
        request = screen.open(self.q, saved)
        screen.deliver(request, self.index.read(self.q, saved.revision))
        self.assertIs(screen.shown, saved)
        changed = self.edit(self.items[:1])
        request = screen.open(self.q, saved)
        screen.deliver(request, self.index.read(self.q, saved.revision))
        self.assertEqual(screen.shown, changed)
        screen.deliver(request, saved)
        self.assertIsNone(screen.shown)
        request = screen.open(self.q)
        screen.deliver(request, changed)
        screen.deliver(request, self.index.read(self.q, changed.revision, bulk=True))
        self.assertEqual(screen.shown.status, "full")

    def test_switch_and_late_reply(self):
        screen = Screen()
        request = screen.open(self.q)
        screen.deliver(request, self.original)
        response = self.index.read(self.q, self.original.revision, bulk=True)
        screen.open(replace(self.q, viewer="other"))
        screen.deliver(request, response)
        self.assertIsNone(screen.shown)
        current = screen.open(self.q)
        screen.deliver(current, self.original)
        self.assertEqual(screen.shown, self.original)
        self.index.edit("local", "catalog", ())
        screen.open(self.q)  # Host notified this screen of invalidation.
        screen.deliver(current, response)
        self.assertIsNone(screen.shown)


if __name__ == "__main__":
    unittest.main(verbosity=2)
