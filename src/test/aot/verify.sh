#!/bin/sh
# Run inside an ephemeral eclipse-temurin:25-jre container with /app.jar mounted read-only.
set -eu
cd "$(mktemp -d)"
java -Djarmode=tools -jar /app.jar extract --layers --application-filename application.jar --destination extracted
mkdir runtime
for layer in dependencies spring-boot-loader snapshot-dependencies application; do
    cp -R "extracted/$layer/." runtime/
done
cd runtime
set -- -Dspring.context.exit=onRefresh -Dspring.datasource.url=jdbc:h2:mem:aotdb \
    -Dspring.datasource.driver-class-name=org.h2.Driver -jar application.jar
unset JWT_SECRET
JWT_SECRET="$(od -An -N32 -tx1 /dev/urandom | tr -d ' \n')" java -XX:AOTCacheOutput=app.aot "$@"
test -s app.aot
JWT_SECRET="$(od -An -N32 -tx1 /dev/urandom | tr -d ' \n')" java -XX:AOTCache=app.aot -XX:AOTMode=on -Xlog:aot=info "$@"
if java -XX:AOTCache=app.aot "$@" >missing.log 2>&1; then
    echo "Application unexpectedly started without a deployment secret" >&2
    exit 1
fi
grep -q JWT_SECRET missing.log
SPRING_PROFILES_ACTIVE=dev java -XX:AOTCache=app.aot "$@"
echo "AOT and signing configuration checks passed"
