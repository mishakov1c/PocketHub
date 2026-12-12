#!/usr/bin/env python3
"""Fail when resolved Maven dependencies have known OSV advisories.

Input is the text output of `gradle :app:dependencies` for a runtime
configuration. This checks resolved versions, not only declared constraints.
"""
from __future__ import annotations

import argparse
import json
import re
import sys
import urllib.error
import urllib.request
from dataclasses import dataclass

LINE = re.compile(r"^[|+\\\- ]*([A-Za-z0-9_.-]+):([A-Za-z0-9_.-]+):([^ ()]+)")
OSV = "https://api.osv.dev/v1/querybatch"


@dataclass(frozen=True, order=True)
class Dependency:
    group: str
    artifact: str
    version: str

    @property
    def name(self) -> str:
        return self.group + ":" + self.artifact


def parse(text: str) -> list[Dependency]:
    found: dict[tuple[str, str], Dependency] = {}
    for line in text.splitlines():
        match = LINE.match(line.strip())
        if not match:
            continue
        group, artifact, version = match.groups()
        tail = line.strip()[match.end():]
        if "->" in tail:
            version = tail.split("->")[-1].strip().split()[0]
        if group in ("project", "org.gradle") or version in ("FAILED", "unspecified"):
            continue
        if version.startswith("->"):
            continue
        dep = Dependency(group, artifact, version)
        key = (dep.name, dep.version)
        found[key] = dep
    return sorted(found.values())


def query(dependencies: list[Dependency], timeout: float = 30.0) -> dict:
    payload = {
        "queries": [
            {"package": {"ecosystem": "Maven", "name": dep.name}, "version": dep.version}
            for dep in dependencies
        ]
    }
    request = urllib.request.Request(
        OSV,
        data=json.dumps(payload).encode("utf-8"),
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    with urllib.request.urlopen(request, timeout=timeout) as response:
        return json.loads(response.read().decode("utf-8"))


def findings(dependencies: list[Dependency], response: dict) -> list[tuple[Dependency, list[str]]]:
    results = response.get("results", [])
    if not results or len(results) != len(dependencies):
        raise ValueError("OSV returned an empty or mismatched result count")
    result = []
    for dep, item in zip(dependencies, results):
        ids = [v.get("id", "?") for v in item.get("vulns", [])]
        if ids:
            result.append((dep, ids))
    return result


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("dependencies", help="gradle dependencies output file")
    parser.add_argument("--offline", action="store_true", help="parse only; skip OSV")
    parser.add_argument("--min-dependencies", type=int, default=20, help="fail on an incomplete dependency graph")
    args = parser.parse_args()
    with open(args.dependencies, encoding="utf-8", errors="replace") as stream:
        text = stream.read()
    if "FAILED" in text or "Could not resolve" in text:
        print("Gradle reported unresolved dependencies", file=sys.stderr)
        return 1
    dependencies = parse(text)
    print(f"Resolved Maven dependencies: {len(dependencies)}")
    if len(dependencies) < args.min_dependencies:
        print(f"Dependency graph is incomplete: expected at least {args.min_dependencies}", file=sys.stderr)
        return 1
    if args.offline:
        for dep in dependencies[:20]:
            print(f"  {dep.name}:{dep.version}")
        return 0
    try:
        response = query(dependencies)
    except (urllib.error.URLError, TimeoutError, ValueError) as error:
        print(f"OSV query failed: {error}", file=sys.stderr)
        return 2
    problems = findings(dependencies, response)
    if not problems:
        print("No known OSV advisories for resolved dependencies.")
        return 0
    for dep, ids in problems:
        print(f"VULNERABLE {dep.name}:{dep.version}: {', '.join(ids)}")
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
