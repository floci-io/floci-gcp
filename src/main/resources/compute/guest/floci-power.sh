#!/bin/sh
# Tells floci-gcp why the guest stopped, which the container's exit code does not. systemd runs this as the last
# thing before it stops, for a forced shutdown too, with halt, poweroff, reboot or kexec.
case "$1" in
    reboot | poweroff) mkdir -p /var/lib/google && echo "$1" >/var/lib/google/floci-power ;;
esac
