# Vendored libadb

The ADB-over-TLS client the experimental Chrome mode uses to talk to the
phone's own wireless debugging daemon and, through it, to Chrome's DevTools
socket. Built as part of this app since COK-56 so release builds link it and
F-Droid can rebuild everything from source at the tag (the earlier setup
resolved it only from a local Maven repository).

Provenance: sources of the `libadb` module of MuntashirAkon/libadb-android
upstream (a branch copy of the published 3.5.1 sources jar, kept as a private
fork project) with these additive local patches, vendored at fork commit
66cca7a9a74bfbbd224e2ff654601ac25ff2131b (version 3.5.4):

- expose the authenticated peer's TLS certificate and PeerInfo so the app can
  pin the peer by the SPKI digest of the certificate the handshake actually
  verified (3.5.3);
- failed explicit connects close their half-built connection instead of
  leaking it, and the discovery paths honor their documented already-connected
  contract (3.5.4);
- connect(host, port) records the host under the connection lock.

Licenses: each file carries its SPDX header; the module is
`BSD-3-Clause AND (GPL-3.0-or-later OR Apache-2.0)`, consumed here under the
Apache-2.0 branch of the OR, with the BSD-3-Clause terms also applying. The
license texts shipped by the upstream repository are vendored under
`LICENSES/` (copied verbatim from MuntashirAkon/libadb-android; the BSD text
is the upstream SPDX template, the actual copyright holders are named in the
per-file headers). The BouncyCastle dependencies are MIT-style licensed and
resolve from Maven Central. Re-vendor by copying `libadb/src` from the fork
project over this directory and updating the commit above.
