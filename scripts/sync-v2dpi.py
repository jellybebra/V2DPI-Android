"""Refresh the offline routing snapshot from a trusted local V2DPI checkout."""
import argparse
import base64
import json
from pathlib import Path
import subprocess


ROOT = Path(__file__).resolve().parents[1]
SNAPSHOT = ROOT / 'app/src/main/resources/v2dpi-routing.json'
KEY = ROOT / 'engine/payload/catalog-public-key.txt'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('v2dpi', type=Path)
    parser.add_argument('--check', action='store_true', help='Fail if the snapshot or pinned key differs')
    args = parser.parse_args()
    repo = args.v2dpi.resolve()
    upstream = (repo / 'crates/v2dpi-update/public-key.txt').read_text().strip()
    if len(base64.b64decode(upstream, validate=True)) != 32 or KEY.read_text().strip() != upstream:
        raise SystemExit('Signing key changed. Review the key separately before syncing.')
    payload = json.loads(subprocess.check_output(
        ['cargo', 'run', '--quiet', '--locked', '-p', 'v2dpi-update', '--', 'catalog-bundled'],
        cwd=repo))
    snapshot = {name: payload[name] for name in ('revision', 'shared')}
    if snapshot['shared']['schema'] != 1 or snapshot['revision'] < 1:
        raise SystemExit('Unsupported shared routing schema or revision')
    text = json.dumps(snapshot, ensure_ascii=False, sort_keys=True, indent=2) + '\n'
    if SNAPSHOT.is_file() and text == SNAPSHOT.read_text():
        print(f"Android matches V2DPI revision {snapshot['revision']}.")
        return
    if args.check:
        raise SystemExit('Android offline rules differ from V2DPI. Run sync-v2dpi.py without --check.')
    if SNAPSHOT.is_file() and json.loads(SNAPSHOT.read_text())['revision'] > snapshot['revision']:
        raise SystemExit('Refusing to downgrade the offline catalog.')
    SNAPSHOT.parent.mkdir(exist_ok=True)
    SNAPSHOT.write_text(text, encoding='utf-8', newline='\n')
    print(f"Updated Android offline rules to revision {snapshot['revision']}.")


if __name__ == '__main__':
    main()
