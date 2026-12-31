#!/bin/sh
# Sends the metadata server's address on to floci-gcp with a NAT rule. The request still leaves from the
# instance's own address, which is how floci-gcp knows who is asking, and nothing in the guest listens on
# port 80, which would keep the guest's own servers off it.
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
}
RULES
