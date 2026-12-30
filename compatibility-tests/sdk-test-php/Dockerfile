# Alpine packages the grpc extension, which takes many minutes to compile.
FROM alpine:3.25
RUN apk add --no-cache composer php85-bcmath php85-ctype php85-dom php85-pecl-grpc php85-tokenizer php85-xmlwriter
WORKDIR /app

COPY composer.json composer.lock ./
RUN composer install --no-interaction --no-progress

COPY phpunit.xml ./
COPY tests/ tests/

ENV FLOCI_GCP_ENDPOINT=http://floci-gcp:4588
ENV FLOCI_GCP_PROJECT=test-project
ENV GKE_EMULATOR_ENDPOINT=http://container.localhost.floci.io:4588
ENV PUBSUB_EMULATOR_HOST=floci-gcp:4588
ENV FIRESTORE_EMULATOR_HOST=floci-gcp:4588
ENV DATASTORE_EMULATOR_HOST=floci-gcp:4588
# Without it, the extension prints a notice for every client that shares a channel.
ENV GRPC_VERBOSITY=ERROR

RUN mkdir -p /results
# PHPUnit nests its test suites, and the test summary in CI only reads the outer one.
ENTRYPOINT ["sh", "-c", "vendor/bin/phpunit --log-junit /tmp/junit.xml; status=$?; sed -E '/^ *<.?testsuite[ >]/d; s#<testsuites>#&<testsuite name=\"sdk-test-php\">#; s#</testsuites>#</testsuite>&#' /tmp/junit.xml > /results/junit.xml; exit $status"]
