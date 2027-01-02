#!/bin/sh
# Turns a distribution container image into one that boots like a Compute Engine image.
set -eu

if command -v apt-get >/dev/null 2>&1; then
    export DEBIAN_FRONTEND=noninteractive
    # Debian 11 is past its end of life, and its packages have moved to the archive
    if grep -q '^VERSION_CODENAME=bullseye' /etc/os-release; then
        sed -i 's|^deb http://deb.debian.org/|deb http://archive.debian.org/|' /etc/apt/sources.list
    fi
    apt-get update
    apt-get install -y --no-install-recommends \
        systemd systemd-sysv libpam-systemd dbus dbus-user-session \
        openssh-server sudo curl ca-certificates iproute2 lsb-release nftables
    # the base image's policy stops packages from starting their services, as docker build needs; a VM has none
    rm -f /usr/sbin/policy-rc.d
    rm -rf /var/lib/apt/lists/*
elif command -v dnf >/dev/null 2>&1; then
    # EL9 images ship curl-minimal, which conflicts with curl
    command -v curl >/dev/null 2>&1 || dnf install -y curl
    dnf install -y systemd openssh-server sudo iproute nftables
    dnf clean all
else
    echo "Neither apt-get nor dnf is available to install systemd" >&2
    exit 1
fi

# empty, so that each instance gets its own machine ID; D-Bus keeps a copy that systemd would reuse
: >/etc/machine-id
mkdir -p /var/lib/dbus
ln -sf /etc/machine-id /var/lib/dbus/machine-id
# every instance generates its own SSH host keys, on its first boot
rm -f /etc/ssh/ssh_host_*

if [ -n "${FLOCI_DOCKER:-}" ]; then
    sh /floci-guest/docker.sh
fi

cd /floci-guest
cp floci-metadata.service floci-ssh-host-keys.service /etc/systemd/system/
cp floci-metadata.sh /usr/local/sbin/
mkdir -p /etc/tmpfiles.d
cp floci-power.conf /etc/tmpfiles.d/
systemctl enable floci-metadata.service floci-ssh-host-keys.service
# /lib/systemd is where systemd looks on every image: on merged-/usr ones it is /usr/lib/systemd
mkdir -p /lib/systemd/system-shutdown
install -m 755 floci-power.sh /lib/systemd/system-shutdown/floci-power

# rockylinux:8 masks logind, without which an SSH login gets no user session
systemctl unmask systemd-logind.service
# a tmpfs on /tmp needs CAP_SYS_ADMIN, which instances do not have
systemctl mask tmp.mount
# floci-gcp runs the cloud-init stages itself, with the instance's own seed. Skipped by a condition rather than
# masked: `cloud-init status --wait` reports a failure while a stage runs if its unit is masked.
for unit in cloud-init-local.service cloud-init.service cloud-init-network.service cloud-init-main.service \
    cloud-config.service cloud-final.service cloud-init-hotplugd.socket; do
    mkdir -p "/etc/systemd/system/$unit.d"
    printf '[Unit]\nConditionPathExists=/nonexistent\n' >"/etc/systemd/system/$unit.d/floci-gcp.conf"
done
# name the datasource floci-gcp seeds, or cloud-init, finding none at boot, reports itself disabled
mkdir -p /etc/cloud
echo 'datasource: NoCloud' >/etc/cloud/ds-identify.cfg
