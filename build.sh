#!/bin/bash
# Сборка без Gradle (локальная копия скрипта в scripts/). Результат: build/app.apk
exec "$(dirname "$0")/scripts/build.sh" "$(dirname "$0")" "$@"
