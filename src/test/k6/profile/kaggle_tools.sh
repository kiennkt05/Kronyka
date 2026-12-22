# Shared pinned native toolchain. Sourced by the V2 and V3 CPU runners.
# --- Tools: same pinned versions and checksums as run_kaggle.sh ---------------------------------
download() {
  local url=$1 destination=$2 sha=$3
  curl -fLsS --retry 3 --connect-timeout 20 "$url" -o "$destination"
  printf '%s  %s\n' "$sha" "$destination" | sha256sum -c -
}
# conda_install PREFIX SPEC: installs one pinned conda-forge package into its own prefix.
conda_install() {
  local prefix=$1 spec=$2
  if ! [[ -x $tools_dir/bin/micromamba ]]; then
    download https://conda.anaconda.org/conda-forge/linux-64/micromamba-2.10.0-0.tar.bz2 \
      "$tools_dir/micromamba.tar.bz2" 9a97976244929bbae28fb1fae504e74a3e7e6d1932870e3a03321f01b7fbd07b
    tar -xjf "$tools_dir/micromamba.tar.bz2" -C "$tools_dir" bin/micromamba
  fi
  (
    umask 022
    mkdir -p -- "$prefix/conda-meta"
    touch "$prefix/conda-meta/history"
    XDG_CACHE_HOME="$tools_dir/cache" CONDA_PKGS_DIRS="$tools_dir/mamba/pkgs" \
      MAMBA_ROOT_PREFIX="$tools_dir/mamba" "$tools_dir/bin/micromamba" install --no-rc --yes \
      -c https://conda.anaconda.org/conda-forge -p "$prefix" "$spec"
  )
}

mkdir -p -- "$tools_dir"/{jdk,k6}
if ! [[ -x $tools_dir/jdk/bin/java ]]; then
  download 'https://github.com/adoptium/temurin25-binaries/releases/download/jdk-25.0.5.1%2B2/OpenJDK25U-jdk_x64_linux_hotspot_25.0.5.1_2.tar.gz' \
    "$tools_dir/temurin.tar.gz" 760f91b22c3efc9bd1b64ff950598231be82928cc807e30691a0e7a2995a62c0
  tar -xzf "$tools_dir/temurin.tar.gz" -C "$tools_dir/jdk" --strip-components=1
fi
if ! [[ -x $tools_dir/k6/k6 ]]; then
  download https://github.com/grafana/k6/releases/download/v1.6.1/k6-v1.6.1-linux-amd64.tar.gz \
    "$tools_dir/k6.tar.gz" 68df4958a1b089dc6f70a234e07c7ec818922f83b261ca24f3abf79882b13343
  tar -xzf "$tools_dir/k6.tar.gz" -C "$tools_dir/k6" --strip-components=1
fi

if [[ -z ${BENCHMARK_PG_BIN_DIR:-} ]]; then
  pg_prefix="$tools_dir/postgres"
  if ((EUID == 0)); then
    # Keep server binaries reachable by nobody even if the notebook workspace is private.
    pg_prefix=$(mktemp -d /tmp/kronyka-postgres.XXXXXX)
    chmod 755 "$pg_prefix"
  fi
  if ! [[ -x $pg_prefix/bin/postgres ]]; then
    conda_install "$pg_prefix" 'postgresql=18.7=h11d9da8_3'
  fi
  export BENCHMARK_PG_BIN_DIR="$pg_prefix/bin"
  export BENCHMARK_PG_DISTRIBUTION='conda-forge postgresql=18.7=h11d9da8_3'
fi
if [[ $("$BENCHMARK_PG_BIN_DIR/postgres" --version) != 'postgres (PostgreSQL) 18.7' ]]; then
  echo 'PostgreSQL 18.7 is required for this comparison.' >&2
  exit 2
fi
nginx_bin=
if $need_nginx; then
  # The stable 1.30 line of the compose.scale.yaml image (1.30.8); conda-forge only has 1.30.0.
  if ! [[ -x $tools_dir/nginx/bin/nginx ]]; then
    conda_install "$tools_dir/nginx" "$nginx_spec"
  fi
  nginx_bin="$tools_dir/nginx/bin/nginx"
fi
export JAVA_HOME="$tools_dir/jdk" K6_BIN="$tools_dir/k6/k6"
