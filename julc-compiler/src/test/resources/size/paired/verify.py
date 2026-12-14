"""Verify the nine paired programs and optionally the two upstream CIP-113 programs."""
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile

root = Path(__file__).resolve().parent


def verify(project, targets):
    with tempfile.TemporaryDirectory() as directory:
        shutil.copytree(project, directory, dirs_exist_ok=True,
                        ignore=shutil.ignore_patterns("build", "plutus.json", ".git"))
        subprocess.run(["aiken", "build", "-t", "silent"], cwd=directory, check=True)
        blueprint = json.loads((Path(directory) / "plutus.json").read_text())
        if blueprint["preamble"]["compiler"]["version"] != "v1.1.23+8949565":
            raise ValueError("unexpected compiler")
        seen = set()
        for validator in blueprint["validators"]:
            name = validator["title"].split(".")[0]
            if name not in targets:
                continue
            code = bytes.fromhex(validator["compiledCode"])
            width = {0x58: 1, 0x59: 2, 0x5a: 4}[code[0]]
            flat = code[1 + width:]
            if int.from_bytes(code[1:1 + width], "big") != len(flat):
                raise ValueError(name)
            if flat != bytes.fromhex((root / (targets[name] + ".flat.hex")).read_text()):
                raise ValueError("reference drift for " + name)
            seen.add(name)
        if seen != targets.keys():
            raise ValueError("missing references " + str(targets.keys() - seen))


paired = {p.stem: "Bench" + p.stem.title() for p in (root / "aiken/validators").glob("*.ak")}
if len(paired) != 9:
    raise ValueError("expected nine paired sources")
verify(root / "aiken", paired)
if len(sys.argv) > 1:
    verify(Path(sys.argv[1]) / "src/programmable-tokens-onchain-aiken", {
        "issuance_cbor_hex_mint": "PortIssuanceCborHexMint",
        "programmable_logic_base": "PortTypedLogicBase",
    })
