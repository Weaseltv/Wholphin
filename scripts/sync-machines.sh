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
reached is reported and the others are still updated. It exits non-zero when a
main checkout was not brought up to date.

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
# laptop. A machine can have more than one; all of them are updated. The origin
# is checked, because a folder with the right name can hold another repository.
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

# owner/name, however the address is written; never print the address, it can hold a token
repo_id() {
    local url=${1%/} owner
    url=${url%.git}
    owner=${url%/*}
    url=${owner##*[:/]}/${url##*/}
    echo "${url,,}"
}
origin_id=$(repo_id "$(git remote get-url origin)")

# Runs on each machine with the repository, branch and possible checkout paths as arguments.
# shellcheck disable=SC2016
refresh=$(declare -f repo_id)'
set -uo pipefail
expected=$1 branch=$2
shift 2
refresh() {
    local place=$1 failed=0 target current from holder ahead error
    cd "$HOME/$place" || return 1
    if [[ "$(repo_id "$(git remote get-url origin 2>/dev/null)")" != "$expected" ]]; then
        echo "  ~/$place is not a checkout of $expected; left as is"
        return 1
    fi
    git fetch --all --prune --quiet || { echo "  ~/$place: fetch failed"; return 1; }
    target=$(git rev-parse --short "origin/$branch") || { echo "  ~/$place: no origin/$branch"; return 1; }
    current=$(git symbolic-ref --quiet --short HEAD || true)
    if [[ -n "$(git status --porcelain)" ]]; then
        echo "  ~/$place has uncommitted changes; left as is (fetched only)"
        failed=1
    elif [[ -z "$current" && -z "$(git for-each-ref --count=1 --contains HEAD refs/heads refs/remotes refs/tags)" ]]; then
        # Moving HEAD would leave these commits hard to find. A stash or a T3
        # checkpoint can still hold them, but those go away, so they do not count.
        echo "  ~/$place is detached with commits that are on no branch; left as is (fetched only)"
        failed=1
    elif [[ "$current" == "$branch" ]] || { [[ -n "$current" ]] && git switch --quiet --no-overwrite-ignore "$branch" 2>/dev/null; }; then
        [[ "$current" == "$branch" ]] && from= || from="$current -> "
        if error=$(git merge --ff-only --quiet --no-overwrite-ignore "origin/$branch" 2>&1); then
            ahead=$(git rev-list --count "origin/$branch..HEAD")
            ((ahead)) && ahead=", plus $ahead local commit(s) not on origin/$branch" || ahead=
            echo "  ~/$place $from$branch at $target$ahead"
        else
            if git merge-base --is-ancestor HEAD "origin/$branch"; then
                echo "  ~/$place $from$branch could not be fast-forwarded: ${error:-git gave no reason}"
            else
                echo "  ~/$place $from$branch has local commits; not fast-forwarded"
            fi
            failed=1
        fi
    elif error=$(git switch --quiet --no-overwrite-ignore --detach "origin/$branch" 2>&1); then
        # Was detached already, or the branch is checked out in another worktree
        echo "  ~/$place ${current:+$current -> }origin/$branch at $target"
    else
        echo "  ~/$place ${current:-(detached)} could not be switched to $branch: ${error:-git gave no reason}"
        failed=1
    fi
    if [[ "$(git symbolic-ref --quiet --short HEAD || true)" != "$branch" ]]; then
        if error=$(git fetch --quiet . "refs/remotes/origin/$branch:refs/heads/$branch" 2>&1); then
            echo "  local $branch branch at $target"
        else
            holder=$(git worktree list --porcelain | awk -v b="refs/heads/$branch" '\''/^worktree /{w=substr($0, 10)} $0=="branch "b{print w}'\'')
            if [[ -n "$holder" ]]; then
                error="checked out in $holder"
            elif [[ -n "$(git rev-list -n 1 "origin/$branch..refs/heads/$branch" 2>/dev/null)" ]]; then
                error="has local commits"
            fi
            echo "  local $branch branch not updated (${error:-git gave no reason}); branch from origin/$branch"
        fi
    fi
    echo "  latest: $(git log -1 --format="%h %cd %s" --date=short "origin/$branch")"
    return "$failed"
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
bash -c "$refresh" refresh "$origin_id" "$branch" "${places[@]}" || status=1
for peer in "${peers[@]}"; do
    read -r alias name <<<"$peer"
    echo "$(basename "$main_checkout") on $name:"
    if ! ssh -o BatchMode=yes -o ConnectTimeout=10 -o ServerAliveInterval=15 "$alias" bash -s -- "$(printf '%q ' "$origin_id" "$branch" "${places[@]}")" <<<"$refresh"; then
        echo "  $name was not fully refreshed; report this to the owner" >&2
        status=1
    fi
done
exit "$status"
