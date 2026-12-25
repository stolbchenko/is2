#!/usr/bin/env bash
set -euo pipefail
target=${IS1_SSH_TARGET:-s467604@se.ifmo.ru}
case ${1:-} in
    web)
        ports=(-L 127.0.0.1:16850:127.0.0.1:16850
               -L 127.0.0.1:15432:pg:5432
               -L 127.0.0.1:19000:127.0.0.1:31024)
        ;;
    db)
        ports=(-L 127.0.0.1:25433:pg:5432
               -R 127.0.0.1:25432:127.0.0.1:25433)
        ;;
    *) echo 'Используйте tunnel.sh web или tunnel.sh db' >&2; exit 2 ;;
esac
exec ssh -p 2222 -N -o ExitOnForwardFailure=yes -o ServerAliveInterval=30 "${ports[@]}" "$target"
