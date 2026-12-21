#!/usr/bin/env bash
# Prepares the file systems for HugePageCheck.java on Linux: reserves huge pages, mounts hugetlbfs and two tmpfs with
# transparent huge pages, owned by the user calling sudo; teardown undoes it. Needs root.
set -euo pipefail

HUGETLBFS=/mnt/mmap-huge
THP_ALWAYS=/mnt/mmap-thp-always
THP_ADVISE=/mnt/mmap-thp-advise

usage() {
    cat <<EOF
Usage: sudo $0 setup [<huge pages>]
         reserves huge pages (default 128) and mounts, owned by the user calling sudo:
           $HUGETLBFS        hugetlbfs, default huge page size
           $THP_ALWAYS  tmpfs, huge=always
           $THP_ADVISE  tmpfs, huge=advise
       sudo $0 teardown
         unmounts them and releases the reserved huge pages
EOF
}

mounted() {
    mountpoint -q "$1"
}

setup() {
    local pages=${1:-128}
    local user=${SUDO_USER:-$(id -un)}
    local ids="uid=$(id -u "$user"),gid=$(id -g "$user")"
    sysctl -q -w vm.nr_hugepages="$pages"
    mkdir -p "$HUGETLBFS" "$THP_ALWAYS" "$THP_ADVISE"
    mounted "$HUGETLBFS" || mount -t hugetlbfs -o "$ids,mode=0755" none "$HUGETLBFS"
    mounted "$THP_ALWAYS" || mount -t tmpfs -o "$ids,mode=0755,size=512m,huge=always" none "$THP_ALWAYS"
    mounted "$THP_ADVISE" || mount -t tmpfs -o "$ids,mode=0755,size=512m,huge=advise" none "$THP_ADVISE"
    grep -E '^(HugePages_|Hugepagesize)' /proc/meminfo
    findmnt -n -o TARGET,FSTYPE,OPTIONS "$HUGETLBFS" "$THP_ALWAYS" "$THP_ADVISE" || true
}

teardown() {
    for dir in "$HUGETLBFS" "$THP_ALWAYS" "$THP_ADVISE"; do
        if mounted "$dir"; then umount "$dir"; fi
        rmdir "$dir" 2>/dev/null || true
    done
    sysctl -q -w vm.nr_hugepages=0
}

case "${1:-}" in
    setup) shift; setup "$@" ;;
    teardown) teardown ;;
    -h|--help|"") usage ;;
    *) echo "Unknown command: $1" >&2; usage; exit 2 ;;
esac
