"""Use the production runtime stage with an already built JDK 25 bootJar."""
import argparse
import hashlib
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


def build(tag):
    jar, = (ROOT / "build/libs").glob("*.jar")
    source = (ROOT / "Containerfile").read_text(encoding="utf8")
    runtime = source[source.index("# Stage 2:"):]
    dockerfile = """FROM eclipse-temurin:25-jre-alpine AS builder
WORKDIR /build
COPY *.jar application.jar
RUN java -Djarmode=tools -jar application.jar extract --layers --application-filename application.jar --destination extracted
""" + runtime
    digest = hashlib.sha256(jar.read_bytes()).hexdigest()
    subprocess.run(["docker", "build", "-t", tag, "--label", "kronyka.jar.sha256=" + digest,
                    "-f", "-", str(jar.parent)],
                   input=dockerfile, text=True, check=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("tag")
    build(parser.parse_args().tag)
