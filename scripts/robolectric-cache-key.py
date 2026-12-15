"""Hash Robolectric configuration, without hashing unrelated test bodies.

Conservatively include whole @Config annotations (not just one SDK spelling)
plus properties files. Gradle configuration is hashed separately by the workflow.
"""

import hashlib
import json
from pathlib import Path
import re


inputs = set()
for path in Path("mobile/src/test").rglob("*"):
    if path.name == "robolectric.properties":
        inputs.add(path.read_text())
    elif path.suffix in {".kt", ".java"}:
        source = path.read_text()
        for match in re.finditer(
            r"@(?:org\.robolectric\.annotation\.)?Config\s*\(", source
        ):
            # Balanced parentheses also include intArrayOf(...) and multiline
            # annotations. Keep the whole annotation rather than parsing SDKs.
            depth = 1
            end = match.end()
            while end < len(source) and depth:
                if source[end] == "(":
                    depth += 1
                elif source[end] == ")":
                    depth -= 1
                end += 1
            inputs.add(source[match.start() : end])

# Deduplicate class-level declarations: another test with the same config does
# not need another immutable ~100 MB cache. JSON preserves input boundaries.
print(hashlib.sha256(json.dumps(sorted(inputs)).encode()).hexdigest()[:16])
