"""Closed, synthetic Jellyfin and Requests fixtures. Standard library only."""
import base64
import contextlib
import hashlib
import json
import re
import struct
import threading
import time
import zlib
from collections import Counter
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qsl, urlsplit
from uuid import UUID

MEDIA, REQUESTS = 18196, 18555
SERVER_ID = "01111111111141118111111111111111"
NOW = "2025-01-01T00:00:00Z"
PROFILE = "Fixture Viewer"
ID = "[0-9a-f-]{32,36}"


def uid(number):
    return f"{number:032x}"


def viewer(kid):
    policy = dict.fromkeys("""
        IsAdministrator IsHidden IsDisabled EnableUserPreferenceAccess
        EnableRemoteControlOfOtherUsers EnableSharedDeviceControl EnableRemoteAccess
        EnableLiveTvManagement EnableLiveTvAccess EnableMediaPlayback
        EnableAudioPlaybackTranscoding EnableVideoPlaybackTranscoding EnablePlaybackRemuxing
        ForceRemoteSourceTranscoding EnableContentDeletion EnableContentDownloading
        EnableSyncTranscoding EnableMediaConversion EnableAllDevices EnableAllChannels
        EnableAllFolders EnablePublicSharing
    """.split(), False)
    policy.update(EnableMediaPlayback=True, EnableAllFolders=True, EnableAllDevices=True,
                  InvalidLoginAttemptCount=0, LoginAttemptsBeforeLockout=0, MaxActiveSessions=0,
                  RemoteClientBitrateLimit=0, AuthenticationProviderId="fixture",
                  PasswordResetProviderId="fixture", SyncPlayAccess="None")
    if kid:
        policy["MaxParentalRating"] = 7
    return dict(Id=uid(2 if kid else 1), Name="Fixture Junior" if kid else PROFILE,
                ServerId=SERVER_ID, HasPassword=True, HasConfiguredPassword=True,
                HasConfiguredEasyPassword=False, PrimaryImageTag="synthetic", Policy=policy)


def artwork():
    """Deterministic RGB PNG. Real decode, cache and draw paths without external art."""
    def chunk(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))
    rows = b"".join(b"\x00" + bytes((y, 96, 210 - y)) * 120 for y in range(180))
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", 120, 180, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(rows)) + chunk(b"IEND", b""))


PNG = artwork()
INFO = dict(Id=SERVER_ID, ServerName="Local fixture", ProductName="Jellyfin",
            Version="10.11.0", StartupWizardCompleted=True)
PREFS = dict(CustomPrefs={}, RememberIndexing=False, PrimaryImageHeight=180, PrimaryImageWidth=120,
             ScrollDirection="Vertical", ShowBackdrop=True, RememberSorting=False,
             SortOrder="Ascending", ShowSidebar=False)
CONNECT = dict(Authenticated=True, Secret="fixture-login", Code="123456", DeviceId="test",
               DeviceName="Emulator", AppName="Fixture", AppVersion="1", DateAdded=NOW)
PROGRESS = dict(v=1, boot="synthetic", rev=1, observedAt=NOW, requests=[])


def item(number, kind, name, **extra):
    return dict(Id=uid(number), ServerId=SERVER_ID, Type=kind, Name=name, SortName=name,
                ImageTags={"Primary": "test"}, OfficialRating="G", Genres=["Adventure"],
                LockedFields=[], ProductionYear=2025, PremiereDate=NOW, DateCreated=NOW, **extra)


def title(number, kid=False):
    kind = "Movie" if number < 2737 or kid else "Series"
    name = ("Junior" if kid else "Orbit") + f" {kind} {number:04d}"
    return item(number, kind, name, IsFolder=kind == "Series", RunTimeTicks=54000000000,
                MediaType="Video", ProviderIds={"Tmdb": str(number)},
                UserData=dict(ItemId=uid(number), Key=str(number), Played=False, PlayCount=0,
                              IsFavorite=False, PlaybackPositionTicks=0))


LIBRARIES = [item(i, "CollectionFolder", name, CollectionType=kind, IsFolder=True)
             for i, name, kind in ((10, "Collections", "boxsets"), (11, "Movies", "movies"),
                                   (12, "TV Shows", "tvshows"))]
NETFLIX = item(20, "BoxSet", "Netflix", IsFolder=True, ChildCount=2296,
               Tags=["WeaselPlex Streaming", "WeaselPlex Group: Streaming Services"])
KIDS = item(21, "BoxSet", "Junior Picks", IsFolder=True, ChildCount=12, Tags=["WeaselPlex Kids"])
GROUPS = [item(i, "BoxSet", f"Spotlight {i:03d}", Tags=["WeaselPlex Group: " + group],
               IsFolder=True, ChildCount=12)
          for i, group in enumerate(["New & Trending"] * 40 + ["Moods & Picks"] * 40, 100)]
CATALOG = {obj["Id"]: obj for obj in LIBRARIES + GROUPS + [NETFLIX, KIDS]}
CATALOG.update((uid(i), title(i)) for i in range(1000, 3297))
KID_TITLES = [title(i, True) for i in range(4000, 4012)]
CATALOG.update((obj["Id"], obj) for obj in KID_TITLES)


def page(items, query):
    start = int(query.get("startindex", 0))
    limit = int(query.get("limit", len(items)))
    return dict(Items=items[start:start + limit], TotalRecordCount=len(items), StartIndex=start)


def delayed_response(service, method, path):
    """Apply simulated latency to Requests and signed-in media reads, including SDK user-scoped paths."""
    if service == REQUESTS:
        return True
    if service != MEDIA or method != "GET" or "/images/" in path:
        return False
    if path == "/users/me" or re.fullmatch(rf"/users/{ID}", path):
        return True
    path = re.sub(rf"^/users/{ID}/", "/", path)
    return (path in {"/items", "/userviews", "/views", "/useritems/resume", "/shows/nextup"}
            or path.startswith(("/items/", "/displaypreferences/")))


class Fixture:
    """No remote addresses, filesystem access, arbitrary forwarding, or request logging."""
    def __init__(self, profile="adult", slow_ms=0, membership="same"):
        self.profile = profile
        self.slow_ms = slow_ms
        self.membership = membership
        self.failed = threading.Event()
        self.reason = None
        self.lock = threading.Lock()
        self.counters = Counter()
        self.closing = threading.Event()

    def fail(self, reason):
        with self.lock:
            if not self.failed.is_set():
                self.reason = reason
                self.failed.set()

    def check(self):
        if self.failed.is_set():
            raise RuntimeError(self.reason)

    def count(self, key, amount=1):
        with self.lock:
            self.counters[key] += amount
            return self.counters[key]

    def snapshot(self):
        with self.lock:
            return self.counters.copy()

    def items(self, q, kid):
        parent = q.get("parentid", "").replace("-", "")
        types = set(q.get("includeitemtypes", "").lower().split(","))
        tags = q.get("tags", "").lower()
        if q.get("searchterm", "").lower() == "missingtitle":
            return []
        if q.get("searchterm") and types == {"boxset"}:
            return []
        if "ids" in q:
            ids = q["ids"].replace("-", "").split(",")
            return [CATALOG[i] for i in ids if i in CATALOG and (not kid or CATALOG[i] in KID_TITLES)
                    and not (self.membership == "restricted" and i == uid(1000))]
        if kid:
            return [KIDS] if "boxset" in types else KID_TITLES
        if parent == uid(20):
            self.count("validation" if q.get("limit") in ("0", "1") else "members")
            start = 1001 if self.membership in {"removed", "swapped", "restricted"} else 1000
            extra = [CATALOG[uid(3296)]] if self.membership in {"added", "swapped"} else []
            return extra + [CATALOG[uid(i)] for i in range(start, 3296)]
        if "weaselplex streaming" in tags:
            return [NETFLIX]
        if parent == uid(10) or types == {"boxset"}:
            if tags.startswith("weaselplex group: "):
                return [item for item in GROUPS if any(t.lower() == tags for t in item["Tags"])]
            return GROUPS + [NETFLIX]
        if "collectionfolder" in types:
            return LIBRARIES
        if parent == uid(12) or types == {"series"}:
            return [CATALOG[uid(i)] for i in range(2737, 2777)]
        if types.isdisjoint({"movie", "series", ""}):
            return []
        return [CATALOG[uid(i)] for i in range(1001 if self.membership == "restricted" else 1000, 1040)]

    def media(self, method, path, query, headers, body):
        if method == "POST" and path == "/quickconnect/initiate":
            return CONNECT
        if method == "POST" and path == "/users/authenticatewithquickconnect":
            if json.loads(body).get("Secret") != CONNECT["Secret"]:
                raise PermissionError()
            attempt = self.count("signins")
            kid = self.profile == "restricted" or (self.profile == "switched" and attempt == 1)
            return dict(User=viewer(kid), ServerId=SERVER_ID, AccessToken="fixture-junior" if kid else "fixture-adult")
        auth = headers.get("Authorization", "") + headers.get("X-Emby-Authorization", "") + headers.get("X-Emby-Token", "")
        kid = "fixture-junior" in auth
        if method == "POST" and path == "/quickconnect/authorize":
            if not self.snapshot()["initiated"] or query.get("code") != "654321" or "fixture-adult" not in auth:
                raise PermissionError()
            self.count("approved")
            return True
        if method == "POST" and (path in {"/sessions/capabilities/full", "/sessions/logout"}
                                 or re.fullmatch("/displaypreferences/[^/]+", path)):
            return None
        if method != "GET":
            raise LookupError()
        if path == "/system/info/public":
            return INFO
        if path == "/users/public":
            self.count("chooser")
            return [viewer(False), viewer(True)]
        if path == "/quickconnect/enabled":
            return True
        if re.fullmatch(rf"/(users|items)/{ID}/images/\w+(/\d+)?", path) or path == "/userimage":
            return PNG
        if not kid and "fixture-adult" not in auth:
            raise PermissionError()
        if path == "/users/me":
            self.count("verified")
            return viewer(kid)
        # The drawer reads its own configuration with a hyphenated SDK UUID.
        # It cannot stand in for the current-profile check on a measured restore.
        identity = uid(2 if kid else 1)
        if path in {"/users/" + identity, "/users/" + str(UUID(identity))}:
            self.count("user_configuration")
            return viewer(kid)
        if re.fullmatch(r"/displaypreferences/[^/]+", path):
            if path == "/displaypreferences/justwatch-streaming" and not kid:
                # Model the saved server rankings. With no saved Popular list the
                # real app tries to warm an outside provider, forbidden in this APK.
                ranks = ",".join(str(UUID(uid(i))) for i in range(1001, 1021))
                return dict(PREFS, CustomPrefs={"service_popular_nfx": ranks})
            if self.profile == "switched" and not kid and path == "/displaypreferences/weaselplex-profile":
                # The adult signs in second. The account already has a synthetic PIN on this protected TV.
                return dict(PREFS, CustomPrefs={"pin": "2468", "pinUpdatedAt": NOW})
            return PREFS
        path = re.sub(rf"^/users/{ID}/", "/", path)
        if path in {"/userviews", "/views"}:
            return page(LIBRARIES, query)
        if path == "/items":
            return page(self.items(query, kid), query)
        if path == "/items/latest":
            return self.items(query, kid)[:16]
        if path in {"/useritems/resume", "/items/resume"}:
            entries = KID_TITLES[:6] if kid else [CATALOG[uid(i)] for i in range(1010, 1016)]
            return page([dict(entry, UserData=dict(entry["UserData"], LastPlayedDate=NOW,
                                                   PlaybackPositionTicks=9000000000)) for entry in entries], query)
        if path in {"/shows/nextup", "/genres", "/persons", "/studios", "/years",
                    "/playlists", "/shows/upcoming"} or re.fullmatch(rf"/items/{ID}/similar", path):
            return page([], query)
        if re.fullmatch(rf"/items/{ID}/themesongs", path):
            return dict(Items=[], TotalRecordCount=0, StartIndex=0, OwnerId=uid(1000))
        if re.fullmatch(rf"/items/{ID}/(specialfeatures|localtrailers|ancestors)", path):
            return []
        if re.fullmatch(rf"/items/{ID}", path):
            entry = CATALOG[path.split("/")[-1].replace("-", "")]
            if self.membership == "restricted" and entry["Id"] == uid(1000):
                raise PermissionError()
            if kid and entry not in LIBRARIES + KID_TITLES + [KIDS]:
                raise PermissionError()
            return entry
        if path in {"/items/filters", "/items/filters2"}:
            return dict(Genres=[], Tags=[], OfficialRatings=[], Years=[], People=[], Studios=[],
                        VideoTypes=[], Series=[], Artists=[], AlbumArtists=[], Composers=[],
                        AudioCodecs=[], VideoCodecs=[], Containers=[], Players=[], Developers=[],
                        Publishers=[], GameSystems=[])
        if path == "/localization/parentalratings":
            return []
        raise LookupError()

    def requests(self, method, path, headers, body):
        if (method, path) == ("GET", "/api/v1/status"):
            return {"version": "fixture"}
        if (method, path) == ("POST", "/api/v1/auth/jellyfin/quickconnect/initiate"):
            self.count("initiated")
            return dict(code="654321", secret="fixture-requests")
        if (method, path) == ("POST", "/api/v1/auth/jellyfin/quickconnect/authenticate"):
            if not self.snapshot()["approved"] or json.loads(body).get("secret") != "fixture-requests":
                raise PermissionError()
            self.count("requests_signins")
            return {}
        if method != "GET":
            raise LookupError()
        if path == "/api/v1/settings/public":
            return dict(initialized=True, cacheImages=True)
        if "connect.sid=fixture" not in headers.get("Cookie", ""):
            raise PermissionError()
        if path == "/api/v1/auth/me":
            return dict(id=2, username=PROFILE, permissions=8)
        if path == "/api/v1/request":
            self.count("status_refresh")
            return dict(pageInfo=dict(page=1, pages=1, results=0), results=[])
        if path == "/api/v1/search":
            return dict(page=1, totalPages=1, totalResults=0, results=[])
        if path in {"/progress/v1/snapshot", "/progress/v1/stream"}:
            return PROGRESS
        raise LookupError()

    def handler(self, service):
        fixture = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *args):
                pass

            def send_error(self, code, *args):
                fixture.fail(f"Unexpected HTTP {code}")
                self.close_connection = True

            def websocket(self):
                key = self.headers["Sec-WebSocket-Key"]
                digest = hashlib.sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()
                self.send_response(101)
                self.send_header("Upgrade", "websocket")
                self.send_header("Connection", "Upgrade")
                self.send_header("Sec-WebSocket-Accept", base64.b64encode(digest).decode())
                self.end_headers()
                self.close_connection = True
                fixture.closing.wait(180)

            def respond(self):
                path = ""
                try:
                    url = urlsplit(self.path)
                    path = url.path.lower().rstrip("/")
                    query = {k.lower(): v for k, v in parse_qsl(url.query)}
                    size = int(self.headers.get("Content-Length", "0"))
                    if url.netloc or url.scheme or not 0 <= size <= 1048576 or "Transfer-Encoding" in self.headers:
                        raise ValueError()
                    body = self.rfile.read(size)
                    fixture.count("http")
                    if fixture.failed.is_set():
                        status, data = 429, {}
                    elif service == MEDIA and path == "/socket" and self.headers.get("Upgrade", "").lower() == "websocket":
                        return self.websocket()
                    else:
                        if fixture.slow_ms and delayed_response(service, self.command, path):
                            time.sleep(fixture.slow_ms / 1000)
                        if service == MEDIA:
                            data = fixture.media(self.command, path, query, self.headers, body)
                        else:
                            data = fixture.requests(self.command, path, self.headers, body)
                        status = 204 if data is None else 200
                except PermissionError:
                    status, data = 401, {}
                except LookupError:
                    status, data = 404, {}
                except (ValueError, TypeError, AttributeError, OSError):
                    status, data = 400, {}
                if status >= 400:
                    # Report only a static endpoint family. Never include the request path/query.
                    families = {"users", "items", "sessions", "socket", "displaypreferences",
                                "quickconnect", "shows", "system", "api", "progress", "userviews",
                                "library", "images", "genres", "studios", "search", "persons", "useritems",
                                "localization", "views", "userimage", "playlists", "years", "collections"}
                    family = next((s for s in path.split("/") if s in families), "unknown")
                    fixture.fail(f"Fixture returned HTTP {status} on port {service} ({self.command} {family})")
                stream = status == 200 and data is PROGRESS and path == "/progress/v1/stream"
                content = "application/json"
                if data is PNG:
                    content, payload = "image/png", data
                else:
                    payload = b"" if data is None else json.dumps(data, separators=(",", ":")).encode()
                if stream:
                    content = "text/event-stream"
                    payload = b"event: snapshot\ndata: " + payload + b"\n\n"
                try:
                    self.send_response(status)
                    self.send_header("Content-Type", content)
                    if stream:
                        self.close_connection = True
                    else:
                        self.send_header("Content-Length", str(len(payload)))
                    if status == 200 and path.endswith("/quickconnect/authenticate"):
                        self.send_header("Set-Cookie", "connect.sid=fixture; HttpOnly; Path=/")
                    if data is PNG:
                        self.send_header("Cache-Control", "public, max-age=3600")
                    self.end_headers()
                    self.wfile.write(payload)
                    fixture.count("response_bytes", len(payload))
                    if stream:
                        # Keep an idle queue alive during slow software-emulated trials.
                        while not fixture.closing.wait(15):
                            try:
                                self.wfile.write(b": heartbeat\n\n")
                            except OSError:
                                # The app cancels the subscription on a switch or process stop.
                                break
                except OSError:
                    if not fixture.closing.is_set():
                        fixture.fail("Fixture connection failed")

            do_GET = do_POST = do_PUT = respond

        return Handler


@contextlib.contextmanager
def serve(fixture, service):
    class LocalServer(ThreadingHTTPServer):
        request_queue_size = 64

        def handle_error(self, request, client_address):
            if not fixture.closing.is_set():
                fixture.fail("Fixture connection failed")

    with LocalServer(("127.0.0.1", 0), fixture.handler(service)) as server:
        thread = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.1})
        thread.start()
        try:
            yield server.server_port
        finally:
            fixture.closing.set()
            server.shutdown()
            thread.join()
