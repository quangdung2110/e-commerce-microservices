"""Build three single-source-change images for the service staging rehearsal."""

import argparse
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile

from common import ROOT, run, write_json

sys.path.insert(0, str(ROOT / "scripts/ci"))
from plan import plan


CASES = {
    "product-service": (
        "java/services/product-service/src/main/java/com/platform/productservice/ProductServiceApplication.java",
        "        SpringApplication.run(ProductServiceApplication.class, args);",
    ),
    "notification-service": ("go/services/notification-service/cmd/server/main.go", "func main() {"),
    "cart-service": ("go/services/cart-service/cmd/server/main.go", "func main() {"),
}


def build_image(directory, source, item, image):
    dockerfile = source / item["dockerfile"]
    context = source / item["context"]
    command = ["docker", "build", "--progress", "plain", "-t", image]
    saw_central = saw_throttle = False
    with subprocess.Popen(
        [*command, "-f", dockerfile, context], stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
        encoding="utf-8", errors="replace",
    ) as build:
        for line in build.stdout:
            print(line, end="", flush=True)
            saw_central |= "repo.maven.apache.org/maven2" in line
            saw_throttle |= bool(re.search(r"(?:HTTP Status|status code): 429\b", line, re.IGNORECASE))
        status = build.wait()
    if not status:
        return
    if not (item["dir"].startswith("java/") and saw_central and saw_throttle):
        raise subprocess.CalledProcessError(status, build.args)
    print("Maven Central throttled the build. Retrying with the repository's checked mirror.", flush=True)
    fallback = directory / "Dockerfile.maven-mirror"
    fallback.write_text(dockerfile.read_text(encoding="utf-8").replace(
        "RUN mvn ", "RUN --mount=type=secret,id=maven-settings,required=true "
        "mvn --strict-checksums --settings /run/secrets/maven-settings ",
    ), encoding="utf-8")
    settings = ROOT / "scripts/ci/maven-central-mirror.xml"
    subprocess.run([*command, "-f", fallback, "--secret", f"id=maven-settings,src={settings}", context], check=True)


def candidate(directory, source, component, relative, entrypoint):
    path = source / relative
    original = path.read_text(encoding="utf-8")
    if original.count(entrypoint) != 1:
        raise ValueError(f"Expected one startup entrypoint for {component}")
    marker = f"{component} staging candidate"
    if relative.endswith(".java"):
        replacement = f'        System.out.println("{marker}");\n{entrypoint}'
    else:
        replacement = f'{entrypoint}\n\tprintln("{marker}")'
    path.write_text(original.replace(entrypoint, replacement), encoding="utf-8")
    try:
        changed = run(["git", "diff", "--name-only"], cwd=source).splitlines()
        selected = plan(source, changed)["images"]["include"]
        if changed != [relative] or [item["name"] for item in selected] != [component]:
            raise ValueError(f"Expected only the {component} image to be selected")
        image = f"staging-pilot-{component}:{os.environ['GITHUB_SHA'][:12]}-{os.environ['GITHUB_RUN_ATTEMPT']}"
        build_image(directory, source, selected[0], image)
        return {"component": component, "image": image, "source": relative, "marker": marker}
    finally:
        # This is the temporary test checkout, never the user's working tree.
        run(["git", "restore", "--", relative], cwd=source)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="staging-candidates-") as name:
        directory = Path(name)
        source = directory / "source"
        run(["git", "worktree", "add", "--quiet", "--detach", source, "HEAD"], cwd=ROOT)
        try:
            cases = [candidate(directory, source, component, relative, entrypoint)
                     for component, (relative, entrypoint) in CASES.items()]
            write_json(args.output, cases)
        finally:
            run(["git", "worktree", "remove", source], cwd=ROOT)


if __name__ == "__main__":
    main()
