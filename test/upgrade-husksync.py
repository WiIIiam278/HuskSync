#!/usr/bin/env python3
# This script automates most changes required to target and support a specific Minecraft version

"""
Usage: python3 upgrade-husksync.py <version>   (e.g. upgrade-husksync.py 26.2)

Creates/updates files for a new Minecraft version target:
  - bukkit/<version>/gradle.properties
  - fabric/<version>/gradle.properties
  - fabric/root.gradle
  - common/.../DataVersionSupplier.java
  - .github/workflows/ci.yml
  - .github/workflows/release.yml
"""

import json
import os
import re
import sys
import urllib.request
import xml.etree.ElementTree as ET

MCMETA_URL = "https://raw.githubusercontent.com/misode/mcmeta/summary/versions/data.json"
PAPER_METADATA_URL = "https://repo.papermc.io/repository/maven-public/io/papermc/paper/paper-api/maven-metadata.xml"
MANIFEST_URL = "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json"
FABRIC_LOADER_URL = "https://meta.fabricmc.net/v2/versions/loader/{}"
FABRIC_API_METADATA_URL = "https://maven.fabricmc.net/net/fabricmc/fabric-api/fabric-api/maven-metadata.xml"
SGUI_METADATA_URL = "https://maven.nucleoid.xyz/eu/pb4/sgui/maven-metadata.xml"
ADVENTURE_FABRIC_METADATA_URL = "https://repo1.maven.org/maven2/net/kyori/adventure-platform-fabric/maven-metadata.xml"
WILLIAM278_METADATA_URL = "https://repo.william278.net/releases/net/william278/{0}/{0}-fabric/maven-metadata.xml"
JAVA_VERSION = "25"

REPO_ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))


def fetch_text(url):
    # Some Maven repos (e.g. repo.william278.net) reject urllib's default User-Agent
    request = urllib.request.Request(url, headers={"User-Agent": "HuskSync-upgrade-script"})
    with urllib.request.urlopen(request) as r:
        return r.read().decode()


def fetch_json(url):
    return json.loads(fetch_text(url))


def parse_version(version_str):
    m = re.match(r"^(\d+)\.(\d+)(?:\.(\d+))?$", version_str)
    if not m:
        print(f"Error: '{version_str}' is not a valid Minecraft version (e.g. 26.1, 26.1.2)")
        sys.exit(1)
    major = int(m.group(1))
    minor = int(m.group(2))
    patch = int(m.group(3)) if m.group(3) else 0
    return major, minor, patch


def get_data_version(version_str):
    data = fetch_json(MCMETA_URL)
    for entry in data:
        if entry.get("id") == version_str and entry.get("type") == "release":
            return entry.get("data_version")
    for entry in data:
        if entry.get("id") == version_str:
            return entry.get("data_version")
    print(f"Error: version '{version_str}' not found in mcmeta versions data")
    print(f"  Check available versions at {MCMETA_URL}")
    sys.exit(1)


def get_paper_api_version(version_str):
    xml_text = fetch_text(PAPER_METADATA_URL)
    root = ET.fromstring(xml_text)
    all_versions = root.findall(".//version")

    candidates = []
    for v in all_versions:
        ver = v.text
        if ver and ver.startswith(f"{version_str}."):
            m = re.search(r"\.build\.(\d+)", ver)
            if m:
                build_num = int(m.group(1))
                channel = "alpha"
                if "-stable" in ver.lower():
                    channel = "stable"
                elif "-beta" in ver.lower():
                    channel = "beta"
                candidates.append((build_num, channel, ver))

    if not candidates:
        print(f"Warning: no Paper API builds found for version {version_str}")
        print(f"  Check {PAPER_METADATA_URL}")
        print(f"  Falling back to '{version_str}.build.1-alpha'")
        return f"{version_str}.build.1-alpha"

    stable = [c for c in candidates if c[1] == "stable"]
    beta = [c for c in candidates if c[1] == "beta"]
    alpha = [c for c in candidates if c[1] == "alpha"]

    if stable:
        best = max(stable, key=lambda c: c[0])
        print(f"  Paper API: STABLE build {best[2]}")
        return best[2]
    if beta:
        best = max(beta, key=lambda c: c[0])
        print(f"  Paper API: no STABLE, using BETA build {best[2]}")
        return best[2]
    best = max(alpha, key=lambda c: c[0])
    print(f"  Paper API: no STABLE/BETA, using ALPHA build {best[2]}")
    return best[2]


def fetch_maven_versions(url):
    root = ET.fromstring(fetch_text(url))
    return [v.text for v in root.findall(".//version") if v.text]


def version_key(version_str):
    return tuple(int(p) for p in re.findall(r"\d+", version_str))


def latest_for_minecraft(versions, version_str):
    """Return the highest '<version>+<minecraft>' build for a Minecraft version, or None."""
    matching = [v for v in versions if v.endswith(f"+{version_str}")]
    if not matching:
        return None
    return max(matching, key=lambda v: version_key(v.split("+")[0]))


def read_properties(path):
    props = {}
    with open(path) as f:
        for line in f:
            if "=" in line and not line.lstrip().startswith("#"):
                key, value = line.rstrip("\n").split("=", 1)
                props[key.strip()] = value.strip()
    return props


def previous_fabric_version(version_str):
    """Return the newest existing fabric/<version> target older than the one being added."""
    fabric_dir = os.path.join(REPO_ROOT, "fabric")
    existing = [
        d for d in os.listdir(fabric_dir)
        if re.match(r"^\d+\.\d+(\.\d+)?$", d) and version_key(d) < version_key(version_str)
        and os.path.isfile(os.path.join(fabric_dir, d, "gradle.properties"))
    ]
    if not existing:
        print("Error: no existing Fabric target to base the new one on")
        sys.exit(1)
    return max(existing, key=version_key)


def get_fabric_loader_version(version_str):
    loaders = fetch_json(FABRIC_LOADER_URL.format(version_str))
    stable = [l["loader"]["version"] for l in loaders if l["loader"].get("stable")]
    if stable:
        return stable[0]
    if loaders:
        print("  Fabric loader: no STABLE build, using latest")
        return loaders[0]["loader"]["version"]
    return None


def get_william278_minecraft_version(artifact, lib_version, version_str):
    """
    Uniform and Toilet aren't published for every Minecraft version. Pick the newest
    build of the version fabric/build.gradle pins that targets this version or older.
    """
    versions = fetch_maven_versions(WILLIAM278_METADATA_URL.format(artifact))
    targets = [
        v.split("+", 1)[1] for v in versions
        if v.startswith(f"{lib_version}+") and version_key(v.split("+", 1)[1]) <= version_key(version_str)
    ]
    return max(targets, key=version_key) if targets else None


def get_fabric_properties(version_str, previous):
    """Work out fabric/<version>/gradle.properties, or None if Fabric API has no build yet."""
    fabric_api = latest_for_minecraft(fetch_maven_versions(FABRIC_API_METADATA_URL), version_str)
    if not fabric_api:
        print(f"Warning: no Fabric API build found for {version_str}, skipping Fabric")
        print(f"  Check {FABRIC_API_METADATA_URL}")
        return None
    print(f"  Fabric API:     {fabric_api}")

    previous_props = read_properties(os.path.join(REPO_ROOT, "fabric", previous, "gradle.properties"))
    print(f"  Based on:       fabric/{previous}")

    loader = get_fabric_loader_version(version_str) or previous_props["fabric_loader_version"]
    print(f"  Fabric loader:  {loader}")

    sgui = latest_for_minecraft(fetch_maven_versions(SGUI_METADATA_URL), version_str)
    if sgui:
        print(f"  sgui:           {sgui}")
    else:
        sgui = previous_props["fabric_sgui_version"]
        print(f"  sgui:           no build for {version_str}, keeping {sgui} (check it still works)")

    adventure = fetch_maven_versions(ADVENTURE_FABRIC_METADATA_URL)
    adventure = max(adventure, key=version_key) if adventure else previous_props["fabric_adventure_platform_version"]
    print(f"  Adventure:      {adventure} (latest release, check it supports {version_str})")

    props = [
        ("minecraft_version_range", f">={version_str} <={version_str}"),
        (None, None),
        ("fabric_loader_version", loader),
        ("fabric_api_version", fabric_api),
        ("fabric_permissions_api_version", previous_props["fabric_permissions_api_version"]),
        ("fabric_adventure_platform_version", adventure),
        ("fabric_sgui_version", sgui),
    ]

    # Only override the Uniform/Toilet Minecraft version when there's no build for this one
    with open(os.path.join(REPO_ROOT, "fabric", "build.gradle")) as f:
        build_gradle = f.read()
    for artifact in ("uniform", "toilet"):
        lib_version = re.search(rf"{artifact}-fabric:([\w.-]+)\+", build_gradle).group(1)
        target = get_william278_minecraft_version(artifact, lib_version, version_str)
        if not target:
            print(f"Warning: no {artifact}-fabric {lib_version} build for {version_str} or older")
            continue
        print(f"  {artifact.capitalize() + ':':<15} {lib_version}+{target}")
        if target != version_str:
            props.append((f"fabric_{artifact}_minecraft_version", target))

    props.append(("java_version", JAVA_VERSION))
    return props


def create_fabric_gradle_properties(version_str, props):
    dir_path = os.path.join(REPO_ROOT, "fabric", version_str)
    os.makedirs(dir_path, exist_ok=True)
    path = os.path.join(dir_path, "gradle.properties")
    with open(path, "w") as f:
        f.write("".join(f"{key}={value}\n" if key else "\n" for key, value in props))
    print(f"  Created {path}")


def fabric_node_name(major, minor, patch):
    return f"fabric{major}{minor:02d}" + (f"{patch:02d}" if patch else "")


def edit_fabric_root_gradle(version_str, major, minor, patch, numeric):
    """Register the version with the preprocessor and link it to the previous newest node."""
    path = os.path.join(REPO_ROOT, "fabric", "root.gradle")
    with open(path) as f:
        content = f.read()

    if f'createNode("{version_str}",' in content:
        print(f"  Node for {version_str} already exists, skipping")
        return

    nodes = re.findall(r'(?m)^([ \t]*)def (\w+) = createNode\("[^"]+", (\d+), "\w+"\)', content)
    if not nodes:
        print("Error: could not find existing createNode calls")
        sys.exit(1)
    indent = nodes[0][0]
    newest_numeric, newest_node = max((int(n[2]), n[1]) for n in nodes)
    if newest_numeric > numeric:
        print(f"Error: {version_str} is older than the newest Fabric node ({newest_node}), link it manually")
        sys.exit(1)

    # Minecraft 26.1+ is unobfuscated, so newer nodes use official mappings
    node = fabric_node_name(major, minor, patch)
    mappings = "official" if major >= 26 else "yarn"
    new_def = f'{indent}def {node} = createNode("{version_str}", {numeric}, "{mappings}")\n'
    first_def = re.search(r"(?m)^[ \t]*def \w+ = createNode\(", content)
    content = content[:first_def.start()] + new_def + content[first_def.start():]
    print(f"  Added node {node}")

    strict = re.search(r"(?m)^[ \t]*strictExtraMappings\.set\(true\)\n", content)
    if not strict:
        print("Error: could not find strictExtraMappings in root.gradle")
        sys.exit(1)
    new_link = f"{indent}{node}.link({newest_node}, null)\n"
    content = content[:strict.end()] + new_link + content[strict.end():]
    print(f"  Linked {node} -> {newest_node}")

    with open(path, "w") as f:
        f.write(content)
    print(f"  Updated {path}")


def constant_name(major, minor, patch):
    return f"VERSION{major}_{minor}" + (f"_{patch}" if patch else "")


def create_gradle_properties(version_str, api_version, numeric, version_range, paper_api):
    dir_path = os.path.join(REPO_ROOT, "bukkit", version_str)
    os.makedirs(dir_path, exist_ok=True)
    path = os.path.join(dir_path, "gradle.properties")
    content = (
        f"minecraft_version_range={version_range}\n"
        f"minecraft_version_numeric={numeric}\n"
        f"minecraft_api_version={api_version}\n"
        f"paper_api_version={paper_api}\n"
        f"java_version={JAVA_VERSION}\n"
    )
    with open(path, "w") as f:
        f.write(content)
    print(f"  Created {path}")


def edit_data_version_supplier(major, minor, patch, data_version):
    path = os.path.join(
        REPO_ROOT, "common/src/main/java/net/william278/husksync/util",
        "DataVersionSupplier.java"
    )
    with open(path) as f:
        content = f.read()

    # Each Minecraft version, including patches, maps to a data version
    const_name = constant_name(major, minor, patch)
    version_label = f"{major}.{minor}" + (f".{patch}" if patch else "")

    # Skip versions that already map to a data version, including in a grouped case (e.g. 26.1.2)
    if re.search(rf'case [^\n]*"{re.escape(version_label)}"', content):
        print(f"  '{version_label}' already maps to a data version, skipping")
        return

    # 1. Add constant if not present (existing lines may be indented with tabs or spaces)
    new_const = f"    int {const_name} = {data_version};"
    if re.search(rf"\bint {const_name} = ", content):
        print(f"  Constant {const_name} already exists, skipping")
    else:
        const_pattern = r"(int VERSION\d+(?:_\d+)+ = \d+;)"
        matches = list(re.finditer(const_pattern, content))
        if not matches:
            print("Error: could not find existing VERSION constants")
            sys.exit(1)
        insert_pos = matches[-1].end()
        content = content[:insert_pos] + "\n" + new_const + content[insert_pos:]
        print(f"  Added constant {const_name} = {data_version}")

    # 2. Add switch case before default
    new_case = f"case \"{version_label}\" -> {const_name};"
    default_match = re.search(r"(?m)^([ \t]*default -> .*; // Latest supported version)", content)
    if not default_match:
        print("Error: could not find default case in switch")
        sys.exit(1)
    insert_pos = default_match.start()
    content = content[:insert_pos] + f"            {new_case}\n" + content[insert_pos:]
    print(f"  Added switch case for '{version_label}'")

    # 3. Update default to point to new constant
    default_pattern = r"(default -> )(\w+)(; // Latest supported version)"
    default_line = re.search(default_pattern, content)
    if default_line:
        content = content.replace(
            default_line.group(0),
            f"{default_line.group(1)}{const_name}{default_line.group(3)}"
        )
        print(f"  Updated default to {const_name}")

    with open(path, "w") as f:
        f.write(content)
    print(f"  Updated {path}")


def get_block_items(content, block_key):
    """Return list of items (with leading whitespace) in a YAML list block."""
    pattern = rf"^\s*{re.escape(block_key)}: \|\s*$"
    match = re.search(pattern, content, re.MULTILINE)
    if not match:
        return []
    block_start = match.end()
    lines = content[block_start:].split("\n")
    items = []
    block_indent = None
    for line in lines:
        stripped = line.rstrip()
        if not stripped:
            continue
        line_indent = len(line) - len(line.lstrip())
        if block_indent is None:
            block_indent = line_indent
        if line_indent >= block_indent:
            items.append(line.rstrip())
        else:
            break
    return items


def update_workflow(workflow_file, version_str, platform):
    """Add a new distro entry to a workflow file's publish step, after the platform's existing ones."""
    path = os.path.join(REPO_ROOT, ".github/workflows", workflow_file)
    with open(path) as f:
        content = f.read()

    version_tag = f"{platform}-{version_str}"
    if version_tag in content:
        print(f"  Distro {version_tag} already in {workflow_file}, skipping")
        return

    file_var = "env.version_name" if workflow_file == "ci.yml" else "github.event.release.tag_name"
    jar_platform = "Bukkit" if platform == "paper" else platform.capitalize()

    # The 4 blocks are parallel arrays, so insert at the same index in each
    blocks = [
        ("distro-names", version_tag),
        ("distro-groups", platform),
        ("distro-descriptions", f"{platform.capitalize()} {version_str}"),
        ("files", f"target/HuskSync-{jar_platform}-${{{{ {file_var} }}}}+mc.{version_str}.jar"),
    ]

    groups = [item.strip() for item in get_block_items(content, "distro-groups")]
    for block_key, _ in blocks:
        if len(get_block_items(content, block_key)) != len(groups):
            print(f"Error: {block_key} in {workflow_file} doesn't have {len(groups)} entries")
            sys.exit(1)
    platform_indices = [i for i, group in enumerate(groups) if group == platform]
    index = platform_indices[-1] + 1 if platform_indices else len(groups)

    for block_key, new_line in blocks:
        items = get_block_items(content, block_key)
        item_indent = len(items[0]) - len(items[0].lstrip())

        # Skip past the block header line, then the items before the insert index
        block_match = re.search(rf"^\s*{re.escape(block_key)}: \|\s*$", content, re.MULTILINE)
        insert_after = content.index("\n", block_match.end()) + 1
        for _ in range(index):
            insert_after = content.index("\n", insert_after) + 1
        content = content[:insert_after] + " " * item_indent + new_line + "\n" + content[insert_after:]
        print(f"    {block_key}: added '{new_line}'")

    with open(path, "w") as f:
        f.write(content)
    print(f"  Updated {workflow_file}: added {version_tag}")


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        try:
            manifest = fetch_json(MANIFEST_URL)
            print(f"\nLatest Minecraft release: {manifest['latest']['release']}")
        except Exception:
            pass
        sys.exit(1)

    version_str = sys.argv[1]
    print(f"== Upgrading HuskSync to Minecraft {version_str} ==\n")

    major, minor, patch = parse_version(version_str)
    api_version = f"{major}.{minor}"
    version_range = f">={version_str} <={version_str}"
    numeric = major * 10000 + minor * 100 + patch

    print(f"  Version:        {version_str}")
    print(f"  API version:    {api_version}")
    print(f"  Numeric:        {numeric}")
    print(f"  Version range:  {version_range}")

    print("\n--- Fetching data version ---")
    data_version = get_data_version(version_str)
    print(f"  Data version:   {data_version}")

    print("\n--- Fetching Paper API version ---")
    paper_api = get_paper_api_version(version_str)

    print("\n--- Fetching Fabric versions ---")
    fabric_props = get_fabric_properties(version_str, previous_fabric_version(version_str))

    print("\n--- Bukkit gradle.properties ---")
    create_gradle_properties(version_str, api_version, numeric, version_range, paper_api)

    if fabric_props:
        print("\n--- Fabric gradle.properties ---")
        create_fabric_gradle_properties(version_str, fabric_props)

        print("\n--- Fabric root.gradle ---")
        edit_fabric_root_gradle(version_str, major, minor, patch, numeric)

    print("\n--- DataVersionSupplier.java ---")
    edit_data_version_supplier(major, minor, patch, data_version)

    platforms = ["fabric", "paper"] if fabric_props else ["paper"]
    for workflow_file, name in (("ci.yml", "CI"), ("release.yml", "Release")):
        print(f"\n--- {name} workflow ---")
        for platform in platforms:
            update_workflow(workflow_file, version_str, platform)

    print(f"\n== Upgrade to {version_str} complete ==")
    if fabric_props:
        print("Check the Fabric sources for //#if MC version checks that need the new version")
    print("Review changes with: git diff")
    print('Commit: git add -A && git commit -m "feat: add Minecraft {} support"'.format(version_str))


if __name__ == "__main__":
    main()
