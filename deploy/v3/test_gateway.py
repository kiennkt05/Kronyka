"""Exercise the production retry rules against two isolated, failing upstreams."""
from pathlib import Path
import re
import subprocess
import unittest


class GatewayTest(unittest.TestCase):
    def test_only_reads_can_fail_over(self):
        root = Path(__file__).resolve().parents[2]
        image = re.search(r"image: (nginx:\S+)", (root / "compose.scale.yaml").read_text()).group(1)
        config = "error_log stderr crit;\n" + (root / "deploy/v3/nginx.conf").read_text()
        config = config.replace("worker_processes auto", "worker_processes 1")
        # Disable passive peer suppression so each case starts with both peers available.
        for name, port in (("app", 19001), ("app-2", 19002)):
            config, matches = re.subn(rf"server {name}:8080 [^;]+;",
                                      f"server 127.0.0.1:{port} max_fails=0;", config)
            self.assertEqual(matches, 1)
            config = config.replace("http {", f"""http {{
    server {{
        listen 127.0.0.1:{port};
        location /lost {{ return 444; }}
        location /unavailable {{ return 503; }}
        location /timeout {{ return 504; }}
        location / {{ return 502; }}
    }}""", 1)
        script = """
cat >/tmp/probe.conf
nginx -c /tmp/probe.conf
for path in /lost /unavailable /timeout /api/auctions/1; do
    for method in DELETE POST PUT PATCH GET HEAD; do
        printf "%s %s " "$path" "$method"
        head=""
        if [ "$method" = HEAD ]; then head="-I"; fi
        curl -sS $head -o /dev/null --max-time 3 -X "$method" -w '%{http_code} %header{x-kronyka-upstream}\\n' "http://127.0.0.1$path"
    done
done
"""
        output = subprocess.check_output(["docker", "run", "--rm", "-i", "--network", "none", image,
                                          "sh", "-ec", script], input=config.encode(), timeout=60)
        rows = output.decode().splitlines()
        self.assertEqual(len(rows), 24)
        for line in rows:
            path, method, status, peers = line.split(maxsplit=3)
            with self.subTest(path=path, method=method):
                self.assertEqual(status, {"/timeout": "504", "/unavailable": "503"}.get(path, "502"))
                retry = method in ("GET", "HEAD") and status != "503"
                self.assertEqual(len(peers.split(",")), 2 if retry else 1)


if __name__ == "__main__":
    unittest.main()
