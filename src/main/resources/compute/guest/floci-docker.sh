#!/bin/sh
# Runs dockerd in a network namespace of its own, which pasta connects to the instance's. Started in a user and
# mount namespace by docker.service.
set -eu
touch /run/docker-netns
unshare --net=/run/docker-netns true
pasta --config-net --netns-only --runas 0 --no-map-gw --tcp-ports auto --udp-ports auto --tcp-ns none \
    --udp-ns none --dns-forward 169.254.1.1 --netns /run/docker-netns

# The instance's DNS server can be a loopback address, which only its own namespace reaches: ask through pasta
{
    echo 'nameserver 169.254.1.1'
    sed '/^nameserver/d' /etc/resolv.conf
} >/run/docker-resolv.conf
mount --bind /run/docker-resolv.conf /etc/resolv.conf

# pasta copies one interface only. With the instance's other networks routed too, Docker reaches them, and does not
# take their addresses for its own networks
# shellcheck disable=SC2046
set -- $(nsenter --net=/run/docker-netns ip -4 route show default)
uplink=$5
ip -4 route show scope link | while read -r subnet _ interface _; do
    if [ "$interface" != "$uplink" ]; then
        nsenter --net=/run/docker-netns ip route add "$subnet" dev "$uplink"
    fi
done
exec nsenter --net=/run/docker-netns dockerd
