#!/bin/bash
# Started by the Vantora app inside the Debian runtime (through proot).
# $1 = program file (inside /root/programs), the rest = its arguments.
export HOME=/root USER=root LANG=C.UTF-8 DISPLAY=:1
export PATH=/usr/local/bin:/usr/bin:/bin:/opt/wine/bin
export TMPDIR=/tmp XDG_RUNTIME_DIR=/tmp/xdg
W="${VANTORA_W:-1280}"; H="${VANTORA_H:-720}"

mkdir -p /tmp/.X11-unix /tmp/xdg /root/programs
chmod 1777 /tmp/.X11-unix; chmod 700 /tmp/xdg
rm -f /tmp/.X1-lock /tmp/.X11-unix/X1 /tmp/vnc.sock

# Virtual screen; the app connects to it through a unix socket (its existing VNC viewer)
Xtigervnc :1 -geometry "${W}x${H}" -depth 24 -SecurityTypes None -rfbunixpath /tmp/vnc.sock \
  -localhost -fp built-ins -extension MIT-SHM -ac -AlwaysShared &
XPID=$!
for i in $(seq 1 120); do
  [ -S /tmp/vnc.sock ] && break
  sleep 0.5
done

export WINEPREFIX=/root/.wine WINEARCH=win64 WINEDEBUG=-all WINEDLLOVERRIDES="mscoree,mshtml="
export BOX64_NOBANNER=1 BOX64_PATH=/opt/wine/bin
export BOX64_LD_LIBRARY_PATH=/opt/wine/lib64:/opt/wine/lib:/opt/wine/lib/wine/x86_64-unix:/usr/lib/x86_64-linux-gnu

cd /root/programs
PROGRAM="$1"; shift
echo "== starting $PROGRAM"
box64 /opt/wine/bin/wine64 explorer "/desktop=Vantora,${W}x${H}" "$PROGRAM" "$@"
STATUS=$?
echo "== wine exited with $STATUS"
box64 /opt/wine/bin/wineserver -k 2>/dev/null
kill "$XPID" 2>/dev/null
exit "$STATUS"
