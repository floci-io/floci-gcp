#!/bin/sh
# Adds Docker to a guest, for Container-Optimized OS instances. Docker runs in a user namespace, so that the
# instance needs no --privileged, as in https://github.com/felipecrs/docker-systemd/tree/master/dind
set -eu
. /etc/os-release
export DEBIAN_FRONTEND=noninteractive
install -m 0755 -d /etc/apt/keyrings
curl -fsSL "https://download.docker.com/linux/$ID/gpg" -o /etc/apt/keyrings/docker.asc
echo "deb [signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/$ID $VERSION_CODENAME stable" \
    >/etc/apt/sources.list.d/docker.list
apt-get update
apt-get install -y --no-install-recommends docker-ce docker-ce-cli containerd.io iptables passt uidmap
rm -rf /var/lib/apt/lists/*
# Ubuntu hosts have an AppArmor profile for /usr/bin/pasta, which would apply in the instance too
cp /usr/bin/pasta /usr/local/bin/pasta

cp /floci-guest/floci-docker.service /etc/systemd/system/docker.service
cp /floci-guest/floci-docker.sh /usr/local/sbin/
# dockerd runs containerd itself, which keeps everything on Docker's volume: overlayfs cannot write on top of the
# instance's own
ln -sf /dev/null /etc/systemd/system/containerd.service
ln -sf /dev/null /etc/systemd/system/docker.socket
systemctl enable docker.service
# Docker needs /proc/sys writable, through which these would change the Docker host's kernel
for unit in systemd-sysctl.service systemd-binfmt.service proc-sys-fs-binfmt_misc.automount \
    systemd-modules-load.service systemd-udevd.service systemd-udevd-kernel.socket systemd-udevd-control.socket \
    systemd-udev-trigger.service sys-kernel-debug.mount sys-kernel-config.mount getty@tty1.service \
    console-getty.service; do
    ln -sf /dev/null "/etc/systemd/system/$unit"
done

# Container-Optimized OS ships this to set up Artifact Registry credentials, which floci-gcp does not ask for
printf '#!/bin/sh\n' >/usr/bin/docker-credential-gcr
chmod 755 /usr/bin/docker-credential-gcr
