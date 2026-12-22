#!/usr/bin/env bash
set -euo pipefail
export TZ=UTC
[[ $(uname -s) == Linux && $(uname -m) == x86_64 ]] || { echo 'Requires x86-64 Linux.' >&2; exit 2; }
ulimit -n "$(ulimit -Hn)" 2>/dev/null || true
here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
tools_dir=${BENCHMARK_TOOLS_DIR:-$(mktemp -d /tmp/kronyka-tools.XXXXXX)}
need_nginx=true
nginx_spec='nginx=1.30.0=h18e71d9_0'
source "$here/profile/kaggle_tools.sh"
redis_dir="$tools_dir/redis-7.4.2"
if ! [[ -x $redis_dir/src/redis-server && -x $redis_dir/src/redis-cli ]]; then
  download https://download.redis.io/releases/redis-7.4.2.tar.gz "$tools_dir/redis.tar.gz" \
    4ddebbf09061cbb589011786febdb34f29767dd7f89dbe712d2b68e808af6a1f
  tar -xzf "$tools_dir/redis.tar.gz" -C "$tools_dir"
  # Both top-level targets rebuild shared dependencies in the same directory.
  make -s -C "$redis_dir" -j1 MALLOC=libc OPTIMIZATION=-O2 redis-server redis-cli
fi
export REDIS_BIN_DIR="$redis_dir/src" NGINX_BIN="$nginx_bin"
"$REDIS_BIN_DIR/redis-server" --version | grep -F 'v=7.4.2 '
"$nginx_bin" -v
"$K6_BIN" version
"$JAVA_HOME/bin/java" -version
if [[ ${1:-} == calibration ]]; then
  shift
  exec python3 "$here/profile/calibration.py" "$@"
fi
exec python3 "$here/profile/kaggle_v3.py" "$@"
