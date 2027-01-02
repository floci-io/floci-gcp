#!/bin/sh
# Sends the metadata server's address on to floci-gcp with NAT rules, so that nothing in the guest listens on
# port 80, which would keep the guest's own servers off it. floci-gcp knows who is asking by the address a
# request leaves from. With a second network, the first choice of that address is the one of the default
# route, even when the request then leaves through the other one, so it is masqueraded to the right one.
set -eu
[ -n "${FLOCI_METADATA:-}" ] || exit 0
address=$(getent ahostsv4 "${FLOCI_METADATA%:*}" | head -n 1 | cut -d ' ' -f 1)
nft -f - <<RULES
add table ip floci
delete table ip floci
table ip floci {
    chain output {
        type nat hook output priority -100;
        ip daddr 169.254.169.254 tcp dport 80 dnat to $address:${FLOCI_METADATA##*:}
    }
    chain postrouting {
        type nat hook postrouting priority 100;
        ip daddr $address tcp dport ${FLOCI_METADATA##*:} masquerade
    }
}
RULES

# In an instance with Docker, Artifact Registry images pulled by their Google names come from floci-gcp, and the
# ones it does not have from Google.
for registry in ${FLOCI_REGISTRIES:-}; do
    mkdir -p "/etc/docker/certs.d/$registry"
    # Google is asked for images only: the daemon also asks for an image's referrers, such as its signatures, and
    # Google's 403 to an anonymous caller would fail the pull
    cat >"/etc/docker/certs.d/$registry/hosts.toml" <<TOML
server = "https://$registry"
capabilities = ["pull", "resolve"]

[host."http://$address:${FLOCI_METADATA##*:}/v2/$registry"]
  capabilities = ["pull", "resolve", "referrers", "push"]
  override_path = true
TOML
done
