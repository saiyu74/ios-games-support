#!/bin/sh
set -eu

timedatectl_path=${1:-/usr/bin/timedatectl}
if [ ! -x "$timedatectl_path" ]; then
    echo "time synchronization check is unavailable: $timedatectl_path" >&2
    exit 1
fi

synchronized=$("$timedatectl_path" show --property=NTPSynchronized --value 2>/dev/null || true)
if [ "$synchronized" != "yes" ]; then
    echo "system clock is not synchronized" >&2
    exit 1
fi
