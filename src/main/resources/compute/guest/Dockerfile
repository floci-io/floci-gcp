# The guest image a Compute instance boots: a distribution image plus systemd, sshd and floci-gcp's units.
# floci-gcp builds it on first use, see ComputeGuestImages.
ARG BASE
FROM ${BASE}
# set to add Docker, see docker.sh
ARG FLOCI_DOCKER
USER root
COPY . /floci-guest
RUN sh /floci-guest/install.sh && rm -rf /floci-guest
# systemd's container interface (https://systemd.io/CONTAINER_INTERFACE/): without it, older releases take
# themselves for a virtual machine
ENV container=docker
STOPSIGNAL SIGRTMIN+3
ENTRYPOINT ["/sbin/init"]
