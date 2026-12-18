#!/usr/bin/env bash
# Use only on the disposable Sync Lab CI runner, from repository root.
set -euo pipefail
[[ "${GITHUB_ACTIONS:-}" == true && ( "${GITHUB_REF_NAME:-}" == test/pockethub-sync-lab-windows-loopback || "${GITHUB_REF_NAME:-}" == test/pockethub-sync-lab-lists-pair ) ]]
[[ $# == 1 && -f "$1" ]]
test "$(grep -c '^-----BEGIN CERTIFICATE-----$' "$1")" = 1
if grep -q 'PRIVATE KEY' "$1"; then exit 1; fi
openssl x509 -in "$1" -noout -ext basicConstraints | grep -F 'CA:TRUE'
openssl x509 -in "$1" -checkend 60 -noout
root=app/src/syncLab/res
mkdir -p build "$root/raw"
openssl x509 -in "$1" -outform der -out "$root/raw/sync_lab_ca.der"
sha256sum "$root/raw/sync_lab_ca.der" | tee build/sync-lab-ca-checksum.txt
cat > "$root/xml/sync_lab_network.xml" <<'XML'
<?xml version="1.0" encoding="utf-8"?>
<network-security-config>
    <base-config cleartextTrafficPermitted="false">
        <trust-anchors><certificates src="system"/></trust-anchors>
    </base-config>
    <domain-config cleartextTrafficPermitted="false">
        <domain includeSubdomains="false">10.0.2.2</domain>
        <trust-anchors><certificates src="@raw/sync_lab_ca"/></trust-anchors>
    </domain-config>
</network-security-config>
XML
