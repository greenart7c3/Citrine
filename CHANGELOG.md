## Citrine 3.4.0

- Removed Android ContentProvider support
- Reduced idle CPU and battery usage with Tor enabled by patching Arti's guard manager to idle at 15 s instead of re-scanning the consensus every second, and cancelling `CrashReportSender`'s throwaway `NostrClient` scope after sending
- Improved Nsite discovery speed, scrolling performance, and UX; fixed Nsite installs during event downloads and hardened blob downloading
- Hardened NIP-42 AUTH, NIP-70, and private event authorization across `REQ`, `COUNT`, Negentropy, and live event fanout, including relay-host binding, WebSocket `Origin` validation, and requiring auth over Tor loopback
- Hardened NIP-29 group security: enforce read/write gates across all `h`/`d` tags, scope `9005` moderation and invite keys per group, prevent replayed/out-of-order moderation, consume invites on join, load groups before startup, fail closed on tombstoned groups, and remove hidden-group pagination/oracle leaks
- Hardened event storage and outbound broadcasting: block external broadcasting of protected, private, expired, and restricted group events; enforce NIP-09 deletion author ownership and batch/downloader verification gates; mirror only kind-3 contact lists into history and propagate deletions and wipes
- Hardened web client hosting, Nsite, and NIP-86 management: verify Nsite manifest signatures, stream Blossom blobs with size/timeout bounds, prevent proxy SSRF and HTTP redirects, bound NIP-86 request bodies, validate `Host` headers, and prevent NIP-98 replay
- Hardened Tor/Arti and networking: bound SOCKS5 and onion service concurrency with handshake/connect timeouts, synchronize Tor SOCKS port startup/stop, improve private-IP/Tor URL routing, scope client NIP-42 AUTH, and verify aggregator control-plane events
- Added DoS bounds for tags, subscriptions, filters, thread pools, and Negentropy; chunked SQLite cleanup deletions and hardened Android receivers, `PendingIntent`s, backup rules, and Keystore recovery
- Major internal architecture refactor (ViewModels, dependency injection, split server/UI modules, and reproducible Arti native library verification in release CI)

Download it with [Zapstore](https://zapstore.dev/apps/com.greenart7c3.citrine), [Obtainium](https://github.com/ImranR98/Obtainium), [f-droid](https://f-droid.org/packages/com.greenart7c3.citrine)  or download it directly in the [releases page
](https://github.com/greenart7c3/Citrine/releases/tag/v3.4.0)

If you like my work consider making a [donation](https://greenart7c3.com)

## Verifying the release

In order to verify the release, you'll need to have `gpg` or `gpg2` installed on your system. Once you've obtained a copy (and hopefully verified that as well), you'll first need to import the keys that have signed this release if you haven't done so already:

``` bash
gpg --keyserver hkps://keys.openpgp.org --recv-keys 44F0AAEB77F373747E3D5444885822EED3A26A6D
```

Once you have his PGP key you can verify the release (assuming `manifest-v3.4.0.txt` and `manifest-v3.4.0.txt.sig` are in the current directory) with:

``` bash
gpg --verify manifest-v3.4.0.txt.sig manifest-v3.4.0.txt
```

You should see the following if the verification was successful:

``` bash
gpg: Signature made Fri 13 Sep 2024 08:06:52 AM -03
gpg:                using RSA key 44F0AAEB77F373747E3D5444885822EED3A26A6D
gpg: Good signature from "greenart7c3 <greenart7c3@proton.me>"
```

That will verify the signature on the main manifest page which ensures integrity and authenticity of the binaries you've downloaded locally. Next, depending on your operating system you should then re-calculate the sha256 sum of the binary, and compare that with the following hashes:

``` bash
cat manifest-v3.4.0.txt
```

One can use the `shasum -a 256 <file name here>` tool in order to re-compute the sha256 hash of the target binary for your operating system. The produced hash should be compared with the hashes listed above and they should match exactly.

Previous release notes live in [docs/changelogs](docs/changelogs/README.md).
