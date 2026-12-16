#!/bin/sh
cd "$(dirname "$0")"
echo "Demo hub: open http://localhost:8080/  (Ctrl+C to stop)"
python3 mesh_hub.py --demo
