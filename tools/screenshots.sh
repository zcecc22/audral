#!/usr/bin/env bash
# Renders the review screenshots and publishes them as the README gallery.
#
# 1. Runs every *Screenshots test with -Paudral.screenshots (PNGs in app/build/screenshots/).
# 2. Copies them to docs/screenshots/, removing published shots that no longer exist.
# 3. Rewrites the gallery between <!-- gallery:start --> and <!-- gallery:end --> in README.md.
#
# SHOTS below is the gallery's order and captions. A rendered PNG missing from it, or an entry
# with no PNG, fails the script: the gallery never silently drops or invents a screen.
set -euo pipefail
cd "$(dirname "$0")/.."

SHOTS='
browse-sources|Folders and servers
browse-folder|A folder on a server, some of it downloaded
browse-selection|Choosing what to take offline
browse-empty|First start
download-confirm|What a download will take
downloads|Downloads
player|Now playing, and the queue
settings|Settings
server-editor|A server
'

rm -rf app/build/screenshots
# --rerun: the PNGs were just deleted, and an up-to-date test task would not write them again.
./gradlew -q testDebugUnitTest -Paudral.screenshots --tests '*Screenshots*' --rerun

python3 - "$SHOTS" <<'PY'
import os, shutil, sys
shots = [l.split('|', 1) for l in sys.argv[1].strip().splitlines()]
names = [n for n, _ in shots]
built = sorted(f[:-4] for f in os.listdir('app/build/screenshots') if f.endswith('.png'))
unlisted = sorted(set(built) - set(names))
missing = [n for n in names if n not in built]
if unlisted or missing:
    sys.exit(f'gallery out of step: unlisted {unlisted}, missing {missing}')

os.makedirs('docs/screenshots', exist_ok=True)
for f in os.listdir('docs/screenshots'):
    if f.endswith('.png') and f[:-4] not in names:
        os.remove(os.path.join('docs/screenshots', f))
for n in names:
    shutil.copyfile(f'app/build/screenshots/{n}.png', f'docs/screenshots/{n}.png')

rows = []
for i in range(0, len(shots), 3):
    cells = ''.join(
        f'<td align="center" valign="top"><img src="docs/screenshots/{n}.png" width="240" alt="{c}"><br><sub>{c}</sub></td>'
        for n, c in shots[i:i + 3])
    rows.append(f'<tr>{cells}</tr>')
gallery = ('<!-- gallery:start -->\n<details>\n<summary>All screens (' + str(len(shots)) + ')</summary>\n\n'
           '<table>\n' + '\n'.join(rows) + '\n</table>\n</details>\n<!-- gallery:end -->')

readme = open('README.md').read()
start, end = readme.find('<!-- gallery:start -->'), readme.find('<!-- gallery:end -->')
if start < 0 or end < 0:
    sys.exit('README.md has no <!-- gallery:start --> ... <!-- gallery:end --> markers')
readme = readme[:start] + gallery + readme[end + len('<!-- gallery:end -->'):]
open('README.md', 'w').write(readme)
print(f'{len(shots)} screenshots published to docs/screenshots and the README gallery')
PY
