#!/usr/bin/env python3
"""Check mobile native self-pay domains against VM-executed public vectors."""

import argparse
import ctypes
import hashlib
import hmac
import json
import os
import subprocess
import sys
from pathlib import Path


def main():
    if not __debug__:
        raise SystemExit("Native tests require enabled Python assertions")
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--source", type=Path)
    p.add_argument("--vectors", type=Path)
    p.add_argument("--output", type=Path, required=True)
    args = p.parse_args()
    root = Path(__file__).resolve().parents[1]
    source = args.source or root / "lib/security/src/main/cpp/pq"
    vectors = args.vectors or root / "scripts/fixtures/tos-quantum-self-pay.json"
    out = args.output.resolve()
    out.mkdir(parents=True, exist_ok=True)
    files = [
        "tos_quantum.c",
        "tos_quantum_kdf.c",
        "mldsa65.c",
        "mldsa87.c",
        "vendor/mldsa/mldsa_native.c",
        "vendor/slhdsa/slh_dsa.c",
        "vendor/slhdsa/slh_sha2.c",
        "vendor/slhdsa/sha2_256.c",
        "vendor/slhdsa/sha2_512.c",
    ]
    library = out / ("libqsp.dylib" if sys.platform == "darwin" else "libqsp.so")

    def compile_library(destination, wrapper):
        subprocess.run(
            [
                os.environ.get("CC", "cc"),
                "-dynamiclib" if sys.platform == "darwin" else "-shared",
                "-fPIC",
                "-O2",
                "-std=c99",
                '-DMLD_CONFIG_FILE="mldsa-config.h"',
                *[
                    "-I" + str(source / d)
                    for d in (".", "include", "vendor/mldsa", "vendor/slhdsa")
                ],
                str(wrapper),
                *[str(source / f) for f in files[1:]],
                "-o",
                str(destination),
            ],
            check=True,
        )

    compile_library(library, source / files[0])
    lib = ctypes.CDLL(str(library))
    pointer, size, integer = ctypes.c_void_p, ctypes.c_size_t, ctypes.c_int
    lib.tos_quantum_sign.argtypes = [
        integer,
        integer,
        pointer,
        size,
        pointer,
        size,
        pointer,
        size,
        pointer,
        size,
    ]
    lib.tos_quantum_sign.restype = integer
    lib.tos_quantum_verify.argtypes = [
        integer,
        integer,
        pointer,
        size,
        pointer,
        size,
        pointer,
        size,
    ]
    lib.tos_quantum_verify.restype = integer
    v = json.loads(vectors.read_text())

    def verify(role, purpose, key, digest, signature):
        return (
            lib.tos_quantum_verify(
                role, purpose, key, len(key), digest, len(digest), signature, len(signature)
            )
            == 1
        )

    for row in v["cases"]:
        role = row["role"]
        key = bytes.fromhex(v["primary_key" if role == 1 else "rescue_key"])
        digest, signature = bytes.fromhex(row["request_hash"]), bytes.fromhex(row["signature"])
        assert verify(role, 4, key, digest, signature), row["name"]
        for purpose in (1, 2, 3, 5, 0, 6):
            assert not verify(role, purpose, key, digest, signature), (row["name"], purpose)
    generated = 0
    for role in (1, 2):
        seed = bytes.fromhex(v["primary_seed" if role == 1 else "rescue_seed"])
        key = bytes.fromhex(v["primary_key" if role == 1 else "rescue_key"])
        entropy = b"\xa5" * (32 if role == 1 else 16)
        digest = bytes.fromhex(v["probe"]["digest"])
        for purpose in ((4, 5) if role == 1 else (4, 5, 6, 7)):
            signature = ctypes.create_string_buffer(2420 if role == 1 else 7856)
            assert (
                lib.tos_quantum_sign(
                    role,
                    purpose,
                    seed,
                    len(seed),
                    entropy,
                    len(entropy),
                    digest,
                    len(digest),
                    signature,
                    len(signature),
                )
                == 0
            )
            generated += 1
            assert verify(role, purpose, key, digest, signature.raw)
            for other in set(range(1, 9)) - {purpose}:
                assert not verify(role, other, key, digest, signature.raw)
            corrupted = bytes([signature.raw[0] ^ 1]) + signature.raw[1:]
            assert not verify(role, purpose, key, digest, corrupted)
    lib.tos_quantum_public_key.argtypes = [integer, pointer, size, pointer, size]
    seed = bytes.fromhex(v["primary_seed"])
    digest = bytes.fromhex(v["probe"]["digest"])
    entropy = bytes(range(32))
    for suite, key_size, sig_size in ((5, 1952, 3309), (6, 2592, 4627)):
        key = ctypes.create_string_buffer(key_size)
        signature = ctypes.create_string_buffer(sig_size)
        assert lib.tos_quantum_public_key(suite, seed, len(seed), key, key_size) == 0
        assert lib.tos_quantum_sign(suite, 4, seed, 32, entropy, 32, digest, 32, signature, sig_size) == 0
        generated += 1
        assert verify(suite, 4, key.raw, digest, signature.raw)
        assert not verify(11 - suite, 4, key.raw, digest, signature.raw)
        assert not verify(suite, 4, key.raw, bytes(32), signature.raw)
        for purpose in (1, 2, 3, 5, 6, 7):
            assert not verify(suite, purpose, key.raw, digest, signature.raw)
            assert lib.tos_quantum_sign(suite, purpose, seed, 32, entropy, 32, digest, 32, signature, sig_size) != 0
    fixtures = root / "scripts/fixtures/self-pay-v17"
    phrase = b"coffee glad rail dry pink piano allow announce system shrug term return vague crater silly state quick glow wrestle wink tail derive device recall"
    mnemonic_entropy = hmac.digest(phrase, b"", "sha512")
    master = hashlib.pbkdf2_hmac("sha512", mnemonic_entropy, b"TOS default seed", 100000)[:32]
    lib.tos_quantum_derive_and_wipe.argtypes = [
        integer, pointer, size, pointer, ctypes.c_int32, ctypes.c_uint32, ctypes.c_uint32,
        pointer, pointer, size,
    ]
    for row in json.loads((fixtures / "restore.json").read_text()) + json.loads((fixtures / "subwallets.json").read_text()):
        for material, key_field, seed_size in ((row["suite"], "primary", 32), (2, "rescue", 48)):
            input_master = ctypes.create_string_buffer(master, 32)
            output = ctypes.create_string_buffer(seed_size)
            assert lib.tos_quantum_derive_and_wipe(material, input_master, 32, bytes([0x42]) * 32,
                                                   42, row.get("wallet_id", 0), 0, None, output, seed_size) == 0
            assert input_master.raw == bytes(32)
            expected = bytes.fromhex(row[key_field])
            key = ctypes.create_string_buffer(len(expected))
            assert lib.tos_quantum_public_key(material, output, seed_size, key, len(key)) == 0
            assert key.raw == expected, (row["version"], key_field)
    interop_digest = bytes([0x42]) * 32
    for name, role, purpose in (
        ("primary44", 1, 4), ("primary65", 5, 4), ("primary87", 6, 4),
        ("rescue1", 2, 4), ("rescue2", 2, 6), ("rescue3", 2, 7),
    ):
        public = (fixtures / f"{name}.pk").read_bytes()
        signed = (fixtures / f"{name}.sig").read_bytes()
        seed = bytes([0x22]) * 48 if role == 2 else bytes([0x11]) * 32
        derived = ctypes.create_string_buffer(len(public))
        assert lib.tos_quantum_public_key(role, seed, len(seed), derived, len(public)) == 0
        assert derived.raw == public, name
        assert verify(role, purpose, public, interop_digest, signed), name
        for other in {4, 6, 7} - {purpose}:
            assert not verify(role, other, public, interop_digest, signed), (name, other)
        if role != 2:
            output = ctypes.create_string_buffer(len(signed))
            for rescue_purpose in (6, 7):
                assert lib.tos_quantum_sign(role, rescue_purpose, seed, 32, entropy, 32,
                                            interop_digest, 32, output, len(output)) != 0
    # Collapse the two new domains in an isolated translation unit. The same
    # positive vector must still verify, and the wrong-domain assertion must fail.
    wrapper = (source / "tos_quantum.c").read_text()
    marker = "if (purpose == 4)"
    assert wrapper.count(marker) == 1
    mutation = out / "domain-alias.c"
    mutation.write_text(wrapper.replace(marker, "if (purpose == 4 || purpose == 5)"))
    mutant_path = out / ("libqsp-mutant.dylib" if sys.platform == "darwin" else "libqsp-mutant.so")
    compile_library(mutant_path, mutation)
    mutant = ctypes.CDLL(str(mutant_path))
    mutant.tos_quantum_verify.argtypes = lib.tos_quantum_verify.argtypes
    mutant.tos_quantum_verify.restype = integer
    row = next(row for row in v["cases"] if row["role"] == 1)
    key, digest, signature = (
        bytes.fromhex(v["primary_key"]),
        bytes.fromhex(row["request_hash"]),
        bytes.fromhex(row["signature"]),
    )
    assert (
        mutant.tos_quantum_verify(
            1, 4, key, len(key), digest, len(digest), signature, len(signature)
        )
        == 1
    )
    assert (
        mutant.tos_quantum_verify(
            1, 5, key, len(key), digest, len(digest), signature, len(signature)
        )
        == 1
    )
    assert not verify(1, 5, key, digest, signature)
    swapped = out / "swapped-rescue.c"
    v2, v3 = "TOS-QSP-SLH128S-v2", "TOS-QSP-SLH128S-v3"
    assert wrapper.count(v2) == wrapper.count(v3) == 1
    swapped.write_text(wrapper.replace(v2, "SWAP_CONTEXT").replace(v3, v2).replace("SWAP_CONTEXT", v3))
    swapped_lib = out / ("libswap" + library.suffix)
    compile_library(swapped_lib, swapped)
    swap_verify = ctypes.CDLL(str(swapped_lib)).tos_quantum_verify
    swap_verify.argtypes = lib.tos_quantum_verify.argtypes
    for version, purpose, other in ((2, 6, 7), (3, 7, 6)):
        key = (fixtures / f"rescue{version}.pk").read_bytes()
        signed = (fixtures / f"rescue{version}.sig").read_bytes()
        assert swap_verify(2, purpose, key, len(key), interop_digest, 32, signed, len(signed)) == 0
        assert swap_verify(2, other, key, len(key), interop_digest, 32, signed, len(signed)) == 1
    sources = {
        str(p.relative_to(source)): hashlib.sha256(p.read_bytes()).hexdigest()
        for p in sorted(source.rglob("*"))
        if p.is_file() and p.suffix in (".c", ".h")
    }
    report = dict(
        vm_vectors=len(v["cases"]),
        generated_signatures=generated,
        invalid_domains_rejected=True,
        domain_alias_mutation_detected=True,
        sources=sources,
        source_sha256=hashlib.sha256((source / "tos_quantum.c").read_bytes()).hexdigest(),
        library_sha256=hashlib.sha256(library.read_bytes()).hexdigest(),
        vectors_sha256=hashlib.sha256(vectors.read_bytes()).hexdigest(),
    )
    (out / "report.json").write_text(json.dumps(report, indent=2) + "\n")
    print(json.dumps(report))


if __name__ == "__main__":
    main()
