"""Prepare owner affinity for an offline legacy browser archive migration.

Read owner identifiers from the legacy archive; never copy or alter its files.
Run against an offline backup. The actual legacy data volume must be restored
into the same slot separately by the deployment administrator.
"""
import argparse
import json
from pathlib import Path
import re
import sqlite3
from contextlib import closing


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('legacy_data',type=Path);parser.add_argument('routes_file',type=Path)
    parser.add_argument('--slot',default='slot-a');parser.add_argument('--apply',action='store_true',help='Write only new, nonconflicting owner routes. Default is dry-run.')
    args=parser.parse_args()
    if not re.fullmatch('[a-z0-9-]{1,40}',args.slot) or not args.legacy_data.is_dir():parser.error('Invalid slot or legacy archive directory')
    owners=set()
    files=list(args.legacy_data.glob('*.candidate.json'))+list(args.legacy_data.glob('*.procedure.json'))+list(args.legacy_data.glob('*.finalization.json'))+list(args.legacy_data.glob('*.draft.json'))+list((args.legacy_data/'tasks').glob('*.task.json'))+list((args.legacy_data/'tasks').glob('request-*.json'))
    for path in files:
        if path.is_symlink():raise ValueError('Symlink records require explicit review')
        data=json.loads(path.read_text());metadata=data.get('metadata') or {}
        owner=data.get('owner') or metadata.get('owner')
        if isinstance(owner,str) and owner:owners.add(owner)
    print(f'Found {len(owners)} distinct owners; target slot {args.slot}. Legacy data is unchanged.')
    if not args.apply:return
    if not owners:raise ValueError('No owner receipts found; refusing to seed a route database')
    args.routes_file.parent.mkdir(parents=True,exist_ok=True)
    with closing(sqlite3.connect(args.routes_file)) as conn,conn:
        conn.execute('CREATE TABLE IF NOT EXISTS owner_route (owner TEXT PRIMARY KEY, slot TEXT NOT NULL)')
        conn.execute('BEGIN IMMEDIATE')
        for owner in owners:
            existing=conn.execute('SELECT slot FROM owner_route WHERE owner=?',(owner,)).fetchone()
            if existing and existing[0]!=args.slot:raise ValueError('Existing owner affinity conflicts; no routes updated')
            conn.execute('INSERT OR IGNORE INTO owner_route VALUES (?,?)',(owner,args.slot))
    args.routes_file.chmod(0o600)
    print('Owner routes prepared. Restore the preserved archive into the same slot before startup.')

if __name__=='__main__':main()
