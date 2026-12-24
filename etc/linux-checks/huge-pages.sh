#!/usr/bin/env bash
# Prepares the file systems for HugePageCheck.java on Linux: reserves huge pages, mounts hugetlbfs, tmpfs with
# transparent huge pages and, if mkfs.xfs is installed, xfs on a loop device, owned by the user calling sudo;
# teardown undoes it. Needs root.
set -euo pipefail

HUGETLBFS=/mnt/mmap-huge
THP_ALWAYS=/mnt/mmap-thp-always
THP_ADVISE=/mnt/mmap-thp-advise
THP_WITHIN_SIZE=/mnt/mmap-thp-within-size
THP_SMALL=/mnt/mmap-thp-small
XFS=/mnt/mmap-xfs
XFS_IMAGE=/mnt/mmap-xfs.img

usage() {
    cat <<EOF
Usage: sudo $0 setup [<huge pages>]
         reserves huge pages (default 128) and mounts, owned by the user calling sudo:
           $HUGETLBFS        hugetlbfs, default huge page size
           $THP_ALWAYS  tmpfs, huge=always
           $THP_ADVISE  tmpfs, huge=advise
           $THP_WITHIN_SIZE  tmpfs, huge=within_size
           $THP_SMALL   tmpfs, huge=advise, 16 MB, to fill up
           $XFS         xfs on a 1 GB loop device, if mkfs.xfs is installed (package xfsprogs)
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
    mkdir -p "$HUGETLBFS" "$THP_ALWAYS" "$THP_ADVISE" "$THP_WITHIN_SIZE" "$THP_SMALL"
    mounted "$HUGETLBFS" || mount -t hugetlbfs -o "$ids,mode=0755" none "$HUGETLBFS"
    mounted "$THP_ALWAYS" || mount -t tmpfs -o "$ids,mode=0755,size=512m,huge=always" none "$THP_ALWAYS"
    mounted "$THP_ADVISE" || mount -t tmpfs -o "$ids,mode=0755,size=512m,huge=advise" none "$THP_ADVISE"
    mounted "$THP_WITHIN_SIZE" ||
        mount -t tmpfs -o "$ids,mode=0755,size=512m,huge=within_size" none "$THP_WITHIN_SIZE"
    mounted "$THP_SMALL" || mount -t tmpfs -o "$ids,mode=0755,size=16m,huge=advise" none "$THP_SMALL"
    grep -E '^(HugePages_|Hugepagesize)' /proc/meminfo
    if command -v mkfs.xfs >/dev/null; then
        mkdir -p "$XFS"
        if ! mounted "$XFS"; then
            truncate -s 1G "$XFS_IMAGE"
            mkfs.xfs -q -f "$XFS_IMAGE"
            mount -o loop "$XFS_IMAGE" "$XFS"
            chown "$(id -u "$user"):$(id -g "$user")" "$XFS"
        fi
    else
        echo "mkfs.xfs not found, $XFS not mounted (install xfsprogs)"
    fi
    findmnt -n -o TARGET,FSTYPE,OPTIONS "$HUGETLBFS" "$THP_ALWAYS" "$THP_ADVISE" "$THP_WITHIN_SIZE" "$THP_SMALL" \
        "$XFS" || true
}

teardown() {
    for dir in "$HUGETLBFS" "$THP_ALWAYS" "$THP_ADVISE" "$THP_WITHIN_SIZE" "$THP_SMALL" "$XFS"; do
        if mounted "$dir"; then umount "$dir"; fi
        rmdir "$dir" 2>/dev/null || true
    done
    rm -f "$XFS_IMAGE"
    sysctl -q -w vm.nr_hugepages=0
}

case "${1:-}" in
    setup) shift; setup "$@" ;;
    teardown) teardown ;;
    -h|--help|"") usage ;;
    *) echo "Unknown command: $1" >&2; usage; exit 2 ;;
esac
