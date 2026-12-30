# /// script
# requires-python = ">=3.11"
# dependencies = [
#   "packaging>=24.0",
# ]
# ///
import os
import re
import sys
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET

GOOGLE_MAVEN_URL = "https://maven.google.com"
MAVEN_CENTRAL_URL = "https://repo1.maven.org/maven2"
GRADLE_PLUGIN_PORTAL_URL = "https://plugins.gradle.org/m2"
JETBRAINS_COMPOSE_MAVEN_URL = "https://maven.pkg.jetbrains.space/public/p/compose/dev"
GRADLE_PLUGIN_SUFFIX = ".gradle.plugin"
HTTP_TIMEOUT_SECONDS = 5
USER_AGENT = "PluginToolkit-UpdateChecker/1.0"
MAX_PREVIEW_UPDATES = 3

# Lower ranks sort before final releases (rank 0); post-releases sort above final releases.
_PRERELEASE_RANKS = {
    "snapshot": -6,
    "dev": -5,
    "a": -4,
    "alpha": -4,
    "b": -3,
    "beta": -3,
    "m": -2,
    "milestone": -2,
    "cr": -1,
    "rc": -1,
    "post": 1,
}

_VERSION_SPLIT_RE = re.compile(r"[-+_.]")
_TOKEN_RE = re.compile(r"([a-zA-Z]+)|(\d+)")

try:
    from packaging.version import parse as _packaging_parse_version
    HAS_PACKAGING = True
except ImportError:
    HAS_PACKAGING = False
    _packaging_parse_version = None


def _builtin_parse_version(version_str):
    """Parse a Maven/Gradle version string into a comparable tuple without external deps."""
    raw = str(version_str).strip()
    numeric_parts = []
    prerelease_parts = []
    in_prerelease = False

    for segment in _VERSION_SPLIT_RE.split(raw):
        if not segment:
            continue
        tokens = [
            (0, int(num)) if num else (1, alpha.lower())
            for alpha, num in _TOKEN_RE.findall(segment)
        ]
        if not in_prerelease and len(tokens) == 1 and tokens[0][0] == 0:
            numeric_parts.append(tokens[0][1])
            continue

        in_prerelease = True
        for kind, val in tokens:
            if kind == 1:
                rank = _PRERELEASE_RANKS.get(val, -1)
                prerelease_parts.append((0, rank, val))
            else:
                prerelease_parts.append((1, val, ""))

    # Normalize trailing zeros on the numeric release prefix so 1.2 == 1.2.0.
    while len(numeric_parts) > 1 and numeric_parts[-1] == 0:
        numeric_parts.pop()

    if not prerelease_parts:
        # Final release sits between negative prerelease ranks and positive post-release ranks.
        release_rank = 0
        tail_key = ()
    else:
        first = prerelease_parts[0]
        if first[0] == 0 and first[1] > 0:
            release_rank = 1
        else:
            release_rank = -1
        tail_key = tuple(prerelease_parts)

    return (tuple(numeric_parts), release_rank, tail_key)


def parse_version(version_str):
    """Return a comparable version object using 'packaging' when available."""
    if HAS_PACKAGING and _packaging_parse_version is not None:
        try:
            return (0, _packaging_parse_version(version_str))
        except Exception:
            return (1, _builtin_parse_version(version_str))
    return (1, _builtin_parse_version(version_str))


def load_toml(filepath):
    # Try Python 3.11+ built-in tomllib
    try:
        import tomllib
        with open(filepath, "rb") as f:
            return tomllib.load(f)
    except ImportError:
        pass

    # Try third-party toml
    try:
        import toml
        with open(filepath, "r", encoding="utf-8") as f:
            return toml.load(f)
    except ImportError:
        # Fallback to basic regex parser
        return basic_toml_parse(filepath)


def basic_toml_parse(filepath):
    data = {"versions": {}, "libraries": {}, "plugins": {}}
    current_section = None
    with open(filepath, "r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith("#"):
                continue
            if line.startswith("["):
                section_name = line.strip("[]")
                if section_name in data:
                    current_section = data[section_name]
                else:
                    data[section_name] = {}
                    current_section = data[section_name]
                continue

            if current_section is not None:
                str_match = re.match(r'([a-zA-Z0-9_\-]+)\s*=\s*["\']([^"\']+)["\']', line)
                if str_match:
                    current_section[str_match.group(1)] = str_match.group(2)
                    continue
                dict_match = re.match(r"([a-zA-Z0-9_\-]+)\s*=\s*{(.+)}", line)
                if dict_match:
                    key = dict_match.group(1)
                    props_str = dict_match.group(2)
                    props = {}
                    for prop in props_str.split(","):
                        prop = prop.strip()
                        if "=" in prop:
                            k, v = prop.split("=", 1)
                            props[k.strip()] = v.strip().strip("\"'")
                    current_section[key] = props
    return data


def extract_dependencies(toml_data):
    versions = toml_data.get("versions", {})
    libs = toml_data.get("libraries", {})
    plugins = toml_data.get("plugins", {})

    dependencies = []
    seen = set()

    def add_dependency(group, name, version):
        entry = (group, name, version)
        if entry not in seen:
            seen.add(entry)
            dependencies.append(entry)

    for value in libs.values():
        group, name, version = None, None, None
        if isinstance(value, str):
            parts = value.split(":")
            if len(parts) == 3:
                group, name, version = parts
        elif isinstance(value, dict):
            if "module" in value:
                parts = value["module"].split(":")
                if len(parts) == 2:
                    group, name = parts
            else:
                group = value.get("group")
                name = value.get("name")

            if "version.ref" in value:
                version = versions.get(value["version.ref"])
            elif "version" in value:
                v_val = value["version"]
                if isinstance(v_val, dict) and "ref" in v_val:
                    version = versions.get(v_val["ref"])
                else:
                    version = v_val

        if group and name and isinstance(version, str):
            add_dependency(group, name, version)

    for value in plugins.values():
        group, name, version = None, None, None
        if isinstance(value, str):
            parts = value.split(":")
            if len(parts) == 3:
                group, name, version = parts
        elif isinstance(value, dict):
            id_val = value.get("id")
            if id_val:
                group = id_val
                name = id_val + GRADLE_PLUGIN_SUFFIX

            if "version.ref" in value:
                version = versions.get(value["version.ref"])
            elif "version" in value:
                v_val = value["version"]
                if isinstance(v_val, dict) and "ref" in v_val:
                    version = versions.get(v_val["ref"])
                else:
                    version = v_val

        if group and name and isinstance(version, str):
            add_dependency(group, name, version)

    return dependencies


def get_google_maven_versions(group, name, timeout=HTTP_TIMEOUT_SECONDS):
    url = f"{GOOGLE_MAVEN_URL}/{group.replace('.', '/')}/group-index.xml"
    try:
        req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
        with urllib.request.urlopen(req, timeout=timeout) as response:
            xml_data = response.read()
        root = ET.fromstring(xml_data)
        for child in root:
            if child.tag == name:
                versions = child.get("versions")
                if versions:
                    return versions.split(",")
    except (urllib.error.URLError, TimeoutError, ET.ParseError, OSError):
        pass
    return None


def get_maven_metadata_versions(base_url, group, name, timeout=HTTP_TIMEOUT_SECONDS):
    """Fetch available versions from a standard Maven repository maven-metadata.xml."""
    base = base_url.rstrip("/")
    url = f"{base}/{group.replace('.', '/')}/{name}/maven-metadata.xml"
    try:
        req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
        with urllib.request.urlopen(req, timeout=timeout) as response:
            xml_data = response.read()
        root = ET.fromstring(xml_data)
        versions = [v.text.strip() for v in root.findall(".//version") if v.text and v.text.strip()]
        return versions or None
    except (urllib.error.URLError, TimeoutError, ET.ParseError, OSError):
        pass
    return None


def get_maven_central_versions(group, name, timeout=HTTP_TIMEOUT_SECONDS):
    return get_maven_metadata_versions(MAVEN_CENTRAL_URL, group, name, timeout=timeout)


def get_gradle_plugin_portal_versions(group, name, timeout=HTTP_TIMEOUT_SECONDS):
    return get_maven_metadata_versions(GRADLE_PLUGIN_PORTAL_URL, group, name, timeout=timeout)


def get_jetbrains_compose_versions(group, name, timeout=HTTP_TIMEOUT_SECONDS):
    return get_maven_metadata_versions(JETBRAINS_COMPOSE_MAVEN_URL, group, name, timeout=timeout)


def fetch_versions_for_dependency(group, name):
    """Look up versions across supported repositories based on artifact kind."""
    if name.endswith(GRADLE_PLUGIN_SUFFIX):
        resolvers = (
            ("Gradle Plugin Portal", get_gradle_plugin_portal_versions),
            ("Maven Central", get_maven_central_versions),
            ("Google Maven", get_google_maven_versions),
            ("JetBrains Compose Maven", get_jetbrains_compose_versions),
        )
    else:
        resolvers = (
            ("Google Maven", get_google_maven_versions),
            ("Maven Central", get_maven_central_versions),
            ("JetBrains Compose Maven", get_jetbrains_compose_versions),
            ("Gradle Plugin Portal", get_gradle_plugin_portal_versions),
        )

    for repo_name, resolver in resolvers:
        versions = resolver(group, name)
        if versions:
            return repo_name, versions
    return None, None


def is_newer(v_test, v_current):
    try:
        return parse_version(v_test) > parse_version(v_current)
    except Exception:
        return False


def main():
    filepath = "gradle/libs.versions.toml"
    if len(sys.argv) > 1:
        filepath = sys.argv[1]

    if not os.path.exists(filepath):
        print(f"Error: Could not find {filepath}. Please run this script from the project root.")
        return

    print("Parsing libs.versions.toml...")
    toml_data = load_toml(filepath)
    libs = extract_dependencies(toml_data)

    if not libs:
        print("No dependencies found or failed to parse.")
        return

    if not HAS_PACKAGING:
        print("Note: 'packaging' module not found; using built-in version comparator.")
        print("For full PEP 440 parsing, run with: uv run check_updates.py\n")

    print(f"Checking {len(libs)} dependencies for updates...\n")

    updates_found = False

    for group, name, current_version in libs:
        repo, versions = fetch_versions_for_dependency(group, name)

        if not versions:
            print(
                f"- {group}:{name}: Not found in Google Maven, Maven Central, "
                "Gradle Plugin Portal, or JetBrains Compose Maven."
            )
            continue

        newer_versions = sorted(
            {v for v in versions if is_newer(v, current_version)},
            key=parse_version,
        )

        if newer_versions:
            updates_found = True
            latest = newer_versions[-1]
            all_newer = ", ".join(newer_versions[-MAX_PREVIEW_UPDATES:])
            if len(newer_versions) > MAX_PREVIEW_UPDATES:
                all_newer = "... " + all_newer

            print(f"UPDATE AVAILABLE: {group}:{name}")
            print(f"  Current: {current_version} -> Latest: {latest} ({repo})")
            print(f"  Updates: {all_newer}\n")

    if not updates_found:
        print("All dependencies are up to date!")


if __name__ == "__main__":
    main()
