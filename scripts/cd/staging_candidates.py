"""Build single-source-change images for the service staging rehearsal."""

import argparse
import filecmp
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile

from common import ROOT, write_json
from stage_services import scope_changes

sys.path.insert(0, str(ROOT / "scripts/ci"))
from plan import plan


CASES = {
    "product-service": (
        "java/services/product-service/src/main/java/com/platform/productservice/ProductServiceApplication.java",
        "        SpringApplication.run(ProductServiceApplication.class, args);",
    ),
    "review-service": (
        "java/services/review-service/src/main/java/com/ecommerce/review/ReviewServiceApplication.java",
        "        SpringApplication.run(ReviewServiceApplication.class, args);",
    ),
    "notification-service": ("go/services/notification-service/cmd/server/main.go", "func main() {"),
    "cart-service": ("go/services/cart-service/cmd/server/main.go", "func main() {"),
}


def build_image(directory, context, dockerfile, item, image):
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


def candidate(directory, component, relative, entrypoint):
    selected = plan(ROOT, [relative])["images"]["include"]
    if [item["name"] for item in selected] != [component]:
        raise ValueError(f"Expected only the {component} image to be selected")
    services, migrations, checks = scope_changes(ROOT, [relative])
    if services != {component} or migrations or checks:
        raise ValueError(f"The staging pipeline would release more than {component}")
    item, = selected
    original_context = ROOT / item["context"]
    context = directory / component
    shutil.copytree(original_context, context)
    changed_path = (ROOT / relative).relative_to(original_context)
    path = context / changed_path
    original = path.read_text(encoding="utf-8")
    if original.count(entrypoint) != 1:
        raise ValueError(f"Expected one startup entrypoint for {component}")
    marker = f"{component} staging candidate"
    if relative.endswith(".java"):
        replacement = f'        System.out.println("{marker}");\n{entrypoint}'
    else:
        replacement = f'{entrypoint}\n\tprintln("{marker}")'
    path.write_text(original.replace(entrypoint, replacement), encoding="utf-8")
    original_files = {p.relative_to(original_context) for p in original_context.rglob("*") if p.is_file()}
    copied_files = {p.relative_to(context) for p in context.rglob("*") if p.is_file()}
    changed = {name for name in original_files | copied_files
               if name not in original_files or name not in copied_files
               or not filecmp.cmp(original_context / name, context / name, shallow=False)}
    if changed != {changed_path}:
        raise ValueError(f"Expected exactly one changed source file for {component}: {sorted(changed)}")
    image = f"staging-pilot-{component}:{os.environ['GITHUB_SHA'][:12]}-{os.environ['GITHUB_RUN_ATTEMPT']}"
    dockerfile = context / (ROOT / item["dockerfile"]).relative_to(original_context)
    build_image(directory, context, dockerfile, item, image)
    return {"component": component, "image": image, "source": relative, "marker": marker}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="staging-candidates-") as name:
        directory = Path(name)
        cases = [candidate(directory, component, relative, entrypoint)
                 for component, (relative, entrypoint) in CASES.items()]
        write_json(args.output, cases)


if __name__ == "__main__":
    main()
