#!/bin/sh
# Turns a distribution container image into one that boots like a Compute Engine image.
set -eu

if command -v apt-get >/dev/null 2>&1; then
    export DEBIAN_FRONTEND=noninteractive
    apt-get update
    apt-get install -y --no-install-recommends \
        systemd systemd-sysv libpam-systemd dbus dbus-user-session \
        openssh-server sudo curl ca-certificates iproute2 lsb-release
    rm -rf /var/lib/apt/lists/*
elif command -v dnf >/dev/null 2>&1; then
    # EL9 images ship curl-minimal, which conflicts with curl
    command -v curl >/dev/null 2>&1 || dnf install -y curl
    dnf install -y systemd openssh-server sudo iproute
    dnf clean all
else
    echo "Neither apt-get nor dnf is available to install systemd" >&2
    exit 1
fi

# empty, so that each instance gets its own machine ID
: >/etc/machine-id
# every instance generates its own SSH host keys, on its first boot
rm -f /etc/ssh/ssh_host_*

cd /floci-guest
cp floci-metadata.socket floci-metadata.service floci-reboot.service floci-poweroff.service \
    floci-ssh-host-keys.service /etc/systemd/system/
mkdir -p /etc/tmpfiles.d
cp floci-power.conf /etc/tmpfiles.d/
systemctl enable floci-metadata.socket floci-reboot.service floci-poweroff.service floci-ssh-host-keys.service

# a tmpfs on /tmp needs CAP_SYS_ADMIN, which instances do not have
systemctl mask tmp.mount
# floci-gcp runs the cloud-init stages itself, with the instance's own seed
for unit in cloud-init-local.service cloud-init.service cloud-init-network.service cloud-init-main.service \
    cloud-config.service cloud-final.service cloud-init-hotplugd.socket; do
    ln -sf /dev/null "/etc/systemd/system/$unit"
done
