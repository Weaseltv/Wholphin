#!/usr/bin/env bash
set -euo pipefail

usage() {
    cat <<'EOF'
Usage: scripts/sync-machines.sh

Bring this repository's main checkout up to date with GitHub on this machine
and on the other T3 machines (VPS, ThinkCentre, t3-ovh and the laptop). Run it
from any checkout or worktree of the repo when you finish a task that pushed or
merged code. Push your branch first: GitHub is the only transfer between machines.

On each machine it fetches every remote and fast-forwards the main checkout and
the local default branch (GitHub's default, e.g. main or weaselfin) when that is
safe. It never discards changes, rebases, or touches another thread's worktree;
anything it cannot update safely is reported instead. A machine that cannot be
reached is reported and the others are still updated.

The same script is kept in every WeaselTV repo; keep the copies identical.
EOF
}

if (($#)); then
    usage
    [[ "$1" == -h || "$1" == --help ]] && exit 0
    exit 2
fi

# The T3 machines: hostname, name in reports, SSH alias the others use.
machines=(
    "srv1160496 VPS srv1160496"
    "justin-ThinkCentre-M73 ThinkCentre thinkcentre"
    "t3-ovh t3-ovh t3-ovh"
    "dell-laptop laptop dell-laptop"
)
this=''
peers=()
for machine in "${machines[@]}"; do
    read -r host name alias <<<"$machine"
    if [[ "$(hostname)" == "$host" ]]; then
        this=$name
    else
        peers+=("$alias $name")
    fi
done
if [[ -z "$this" ]]; then
    echo "Unknown machine $(hostname); expected the VPS, the ThinkCentre, t3-ovh or the laptop." >&2
    exit 1
fi

# The main checkout owns the shared .git directory.
common_dir=$(git rev-parse --path-format=absolute --git-common-dir)
main_checkout=$(dirname "$common_dir")
case "$main_checkout" in
    "$HOME"/*) rel_checkout=${main_checkout#"$HOME"/} ;;
    *)
        echo "Main checkout $main_checkout is not under \$HOME." >&2
        exit 1
        ;;
esac
# Where the main checkout can be on a machine, relative to $HOME: the same place
# as here, the usual folders in ~/work, or $HOME itself, where T3 has it on the
# laptop. A machine can have more than one; all of them are updated.
repo=$(basename "$main_checkout")
places=("$rel_checkout")
for place in "work/weaseltv/$repo" "work/weaselfin/$repo" "$repo"; do
    [[ "$place" == "$rel_checkout" ]] || places+=("$place")
done
branch=$(git ls-remote --symref origin HEAD | sed -n 's|^ref: refs/heads/\(.*\)\tHEAD$|\1|p')
if [[ -z "$branch" ]]; then
    echo "Could not read the default branch from origin." >&2
    exit 1
fi

# Runs on each machine with the branch and the possible checkout paths as arguments.
# shellcheck disable=SC2016
refresh='
set -uo pipefail
branch=$1
shift
refresh() {
    local place=$1 target current from holder
    cd "$HOME/$place" || return 1
    git fetch --all --prune --quiet || { echo "  ~/$place: fetch failed"; return 1; }
    target=$(git rev-parse --short "origin/$branch")
    if [[ -n "$(git status --porcelain)" ]]; then
        echo "  ~/$place has uncommitted changes; left as is (fetched only)"
    else
        current=$(git symbolic-ref --quiet --short HEAD || true)
        if [[ "$current" == "$branch" ]] || { [[ -n "$current" ]] && git switch --quiet "$branch" 2>/dev/null; }; then
            if git merge --ff-only --quiet "origin/$branch"; then
                [[ "$current" == "$branch" ]] && from= || from="$current -> "
                echo "  ~/$place $from$branch at $target"
            else
                echo "  ~/$place $branch has local commits; not fast-forwarded"
            fi
        else
            # Detached, or the branch is checked out in another worktree
            git switch --quiet --detach "origin/$branch" && echo "  ~/$place ${current:+$current -> }origin/$branch at $target"
        fi
    fi
    if [[ "$(git symbolic-ref --quiet --short HEAD || true)" != "$branch" ]]; then
        if git fetch --quiet origin "$branch:$branch" 2>/dev/null; then
            echo "  local $branch branch at $target"
        else
            holder=$(git worktree list --porcelain | awk -v b="refs/heads/$branch" '\''/^worktree /{w=$2} $0=="branch "b{print w}'\'')
            echo "  local $branch branch not updated (${holder:+checked out in $holder, or }has local commits); branch from origin/$branch"
        fi
    fi
    echo "  latest: $(git log -1 --format="%h %cd %s" --date=short "origin/$branch")"
}
found= status=0
for place in "$@"; do
    [[ -d "$HOME/$place/.git" ]] || continue
    found=1
    refresh "$place" || status=1
done
[[ -n "$found" ]] || { echo "  no checkout in any of: $*"; exit 1; }
exit "$status"
'

status=0
echo "$(basename "$main_checkout") on $this (this machine):"
bash -c "$refresh" refresh "$branch" "${places[@]}" || status=1
for peer in "${peers[@]}"; do
    read -r alias name <<<"$peer"
    echo "$(basename "$main_checkout") on $name:"
    if ! ssh -o BatchMode=yes -o ConnectTimeout=10 "$alias" bash -s -- "$(printf '%q ' "$branch" "${places[@]}")" <<<"$refresh"; then
        echo "  could not refresh the $name; report this to the owner" >&2
        status=1
    fi
done
exit "$status"
