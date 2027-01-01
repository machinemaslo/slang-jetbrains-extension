#!/bin/sh
# RenderDoc uses getpwuid(), even with a private HOME. Redirect only the worker's
# view of the native profile. Never replace files in the desktop application's profile.
set -eu
# The upstream Linux archive ships only the XCB plugin. Managed replay
# opts in under Xvfb; desktop installations keep their default platform.
if [ "${SLANG_RENDERDOC_QT_PLATFORM:-}" = xcb ]; then
    export QT_QPA_PLATFORM=xcb
fi
profile=$1
shift
entry=$(/usr/bin/getent passwd "$(/usr/bin/id -u)")
home=${entry%:*}
home=${home##*:}
case "$home" in
    /*) ;;
    *) exit 125 ;;
esac
target=$home/.renderdoc
[ ! -L "$target" ] || exit 125
launch='
    [ "$1" -ef "$2" ] || exit 125
    : > "$1/.mounted"
    shift 2
    exec "$@"
'
if [ -x /usr/bin/bwrap ]; then
    if [ -n "${SLANG_RENDERDOC_PYLIBS:-}" ]; then
        # Embedded Python ignores PYTHONDONTWRITEBYTECODE. Keep the pinned
        # library inventory unchanged across captures and IDE worker launches.
        set -- --ro-bind "$SLANG_RENDERDOC_PYLIBS" "$SLANG_RENDERDOC_PYLIBS" \
            -- /bin/sh -ec "$launch" replay "$profile" "$target" "$@"
    else
        set -- -- /bin/sh -ec "$launch" replay "$profile" "$target" "$@"
    fi
    exec /usr/bin/bwrap --die-with-parent --bind / / --dev-bind /dev /dev \
        --bind "$profile" "$target" "$@"
fi

# Stock util-linux. Mount privileges exist only inside the private namespace,
# and are dropped before starting RenderDoc.
[ -d "$target" ] || /usr/bin/mkdir -m 700 -- "$target"
exec /usr/bin/unshare --user --map-current-user --keep-caps --mount --propagation private -- \
    /bin/sh -ec '
        /usr/bin/mount -n --bind "$2" "$3"
        if [ -n "${SLANG_RENDERDOC_PYLIBS:-}" ]; then
            /usr/bin/mount -n -o bind,ro "$SLANG_RENDERDOC_PYLIBS" "$SLANG_RENDERDOC_PYLIBS"
        fi
        launch=$1
        shift
        exec /usr/bin/setpriv --no-new-privs --bounding-set=-all --inh-caps=-all --ambient-caps=-all -- \
            /bin/sh -ec "$launch" replay "$@"
    ' replay "$launch" "$profile" "$target" "$@"
