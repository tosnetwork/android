# Public self-pay interoperability vectors

The reference implementation is tosnetwork/tos at 2a6bca85c3598d38cc93352a349bd89a21bf913e. All inputs below are public test data.

The .pk and .sig files come from the tosctl Rust wallet signer. The signed digest is 32 bytes of 0x42. PRIMARY uses 32 seed bytes of 0x11. RESCUE uses 48 seed bytes of 0x22. The PRIMARY suffix identifies the algorithm and the RESCUE suffix identifies the contract version.

The restore.json rows come from the tosctl contract and signer libraries. The public native phrase is "coffee glad rail dry pink piano allow announce system shrug term return vague crater silly state quick glow wrestle wink tail derive device recall". The password is empty, global ID is 42, and the namespace contains 32 bytes of 0x42. The account, generation, wallet ID, epoch and both nonces are zero. The request uses PRIMARY with an empty action list and deadline 1900000000.

The subwallets.json rows use the same phrase and network. The unsigned wallet ID is also the KDF account index, covering the CLI default of 42 and the uint32 maximum.
