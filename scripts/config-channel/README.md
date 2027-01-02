# Signed config channel (build 229)

When every HTTPS subscription address is blocked, the app reads an Ed25519-signed config list from:

1. **DNS TXT** records of a name the user enters in Tunnels → Signed config channel (e.g. `_mxc.example.com`), through
   domestic recursive resolvers first (they keep answering when the international link is cut), then public ones;
2. **a Google Drive file** (share link or file id).

The app's built-in public key is `SignedConfigChannel.PUBLIC_KEY`. Unsigned, badly signed, expired, future-dated or
older-sequence copies are refused. Accepted configs are imported as ordinary nodes under `mxc://signed-channel`;
they never go into the VIP list or any default list.

Publishing: `MXC_SIGNING_KEY=<private key> python3 mxc-sign.py --configs list.txt --seq <next> --out env.txt --txt txt.txt`,
then upload `env.txt` as the Drive file and publish every line of `txt.txt` as a TXT record on the channel name.
The private key is kept by the owner, never in this repository.
