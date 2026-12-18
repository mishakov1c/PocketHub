"""Issue a short-lived synthetic CA and loopback/emulator server certificate."""
import argparse
from pathlib import Path
import shutil
import subprocess
import tempfile


def issue(out, openssl):
    out = Path(out)
    if out.exists():
        raise FileExistsError("certificate output must be a new directory")
    out.mkdir()
    ca = out / "lab-ca.pem"
    cert = out / "lab-server.pem"
    key = out / "lab-server-key.pem"
    with tempfile.TemporaryDirectory(prefix=".issue-", dir=out) as scratch:
        d = Path(scratch)
        ca_key = d / "ca-key.pem"
        csr = d / "server.csr"
        ext = d / "server.ext"
        ext.write_text("basicConstraints=critical,CA:FALSE\nkeyUsage=critical,digitalSignature,keyEncipherment\nextendedKeyUsage=serverAuth\nsubjectAltName=IP:127.0.0.1,IP:10.0.2.2\n", encoding="ascii")
        def run(*args):
            subprocess.run([str(openssl), *map(str, args)], check=True, timeout=30,
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        run("req", "-x509", "-newkey", "rsa:2048", "-nodes", "-sha256", "-days", "1",
            "-subj", "/CN=Disposable Reminder Sync Lab CA", "-keyout", ca_key, "-out", ca,
            "-addext", "basicConstraints=critical,CA:TRUE,pathlen:0",
            "-addext", "keyUsage=critical,keyCertSign,cRLSign")
        run("req", "-new", "-newkey", "rsa:2048", "-nodes", "-sha256",
            "-subj", "/CN=Disposable Reminder Sync Lab", "-keyout", key, "-out", csr)
        run("x509", "-req", "-in", csr, "-CA", ca, "-CAkey", ca_key,
            "-CAserial", d / "ca.srl", "-CAcreateserial", "-days", "1", "-sha256",
            "-extfile", ext, "-out", cert)
    return ca, cert, key


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("new_directory", type=Path)
    parser.add_argument("--openssl", default=shutil.which("openssl") or
                        r"C:\Program Files\Git\usr\bin\openssl.exe")
    args = parser.parse_args()
    issue(args.new_directory, args.openssl)
    print("Issued temporary lab-ca.pem, lab-server.pem and lab-server-key.pem; no trust store changed.")
