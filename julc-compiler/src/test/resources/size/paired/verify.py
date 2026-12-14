"""Rebuild the nine paired reference programs with Aiken v1.1.23 and verify FLAT."""
import json
from pathlib import Path
import shutil
import subprocess
import tempfile

root = Path(__file__).resolve().parent
with tempfile.TemporaryDirectory() as directory:
    shutil.copytree(root / "aiken", directory, dirs_exist_ok=True)
    subprocess.run(["aiken", "build", "-t", "silent"], cwd=directory, check=True)
    blueprint = json.loads((Path(directory) / "plutus.json").read_text())
    if blueprint["preamble"]["compiler"]["version"] != "v1.1.23+8949565":
        raise ValueError("unexpected compiler")
    programs = {}
    for validator in blueprint["validators"]:
        name = validator["title"].split(".")[0]
        code = bytes.fromhex(validator["compiledCode"])
        width = {0x58: 1, 0x59: 2, 0x5a: 4}[code[0]]
        flat = code[1 + width:]
        if int.from_bytes(code[1:1 + width], "big") != len(flat):
            raise ValueError(name)
        if programs.setdefault(name, flat) != flat:
            raise ValueError("unexpected separate script for " + name)
        if flat != bytes.fromhex((root / ("Bench" + name.title() + ".flat.hex")).read_text()):
            raise ValueError("reference drift for " + name)
    if len(programs) != 9:
        raise ValueError("expected nine references")
