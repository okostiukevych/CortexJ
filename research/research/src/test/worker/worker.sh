case "$1" in
    notebook|training) ;;
    *) exit 1 ;;
esac
read -r input
test "$input" = probe
test "$(id -u)" = 65534
test ! -e /sys/class/net/eth0
grep -q '^NoNewPrivs:.*1' /proc/self/status
grep -q '^CapEff:.*0000000000000000' /proc/self/status
grep -q ' / [^ ]* ro,' /proc/mounts
test ! -w /usr
echo "$1-isolated"
