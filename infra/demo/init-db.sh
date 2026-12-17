#!/bin/sh
(
    set -eu
    while IFS= read -r entry || [ -n "$entry" ]; do
        entry=$(printf '%s' "$entry" | tr -d '\r')
        case "$entry" in
            main/*) path="/sql/main/${entry#main/}" ;;
            test/*) path="/sql/test/${entry#test/}" ;;
            demo/*) path="/demo/${entry#demo/}" ;;
            *) exit 1 ;;
        esac
        MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql --user=root --default-character-set=utf8mb4 "$MYSQL_DATABASE" < "$path"
    done < /demo/sql-files.txt
)
