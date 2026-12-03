#!/usr/bin/env bash
# Run the local AOCI service without scanning ignored heavy or private trees.
set -euo pipefail
root=$(cd -- "$(dirname -- "$0")/.." && pwd -P)
aoci=$(command -v aoci)
bwrap=${AOCI_BWRAP:-$(command -v bwrap || true)}
[[ $aoci = /* && $bwrap = /* && -x $bwrap ]] || { echo 'AOCI needs aoci and bubblewrap on PATH (or AOCI_BWRAP).' >&2; exit 2; }
# rc21 Safe Inventory asks Git to enumerate ignored subtrees before evaluating
# managed-scope rules. Hide those trees rather than moving or deleting them.
mounts=()
for name in .work .cache .gradle .pi .pi-subagents .beads/embeddeddolt .dolt .android bench/audio models dist QwenASR; do
    path=$root/$name
    if [[ -L $path ]]; then
        echo "Unsafe AOCI mask path: $name" >&2; exit 2
    elif [[ -d $path ]]; then
        mounts+=(--tmpfs "$path")
    fi
done
args=(--clearenv --setenv PATH "$PATH" --setenv HOME /tmp --setenv LANG C.UTF-8
      --setenv GIT_CONFIG_NOSYSTEM 1 --setenv GIT_CONFIG_GLOBAL /dev/null --setenv GIT_OPTIONAL_LOCKS 0)
if [[ -n ${AOCI_BOOTSTRAP_INDEX:-} ]]; then
    index=$root/.aoci/bootstrap.index
    [[ $AOCI_BOOTSTRAP_INDEX == 1 && -f $index && ! -L $index ]] || exit 2
    args+=(--setenv GIT_INDEX_FILE "$index")
fi
exec "$bwrap" --unshare-net --die-with-parent --ro-bind / / --dev /dev --proc /proc --tmpfs /tmp \
    --bind "$root" "$root" --ro-bind "$root/.git" "$root/.git" "${mounts[@]}" "${args[@]}" \
    --chdir "$root" -- "$aoci" --repo "$root" "$@"
