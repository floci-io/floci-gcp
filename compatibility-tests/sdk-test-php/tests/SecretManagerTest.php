<?php

declare(strict_types=1);

namespace Floci\Gcp\Compat;

use Google\ApiCore\ApiException;
use Google\Cloud\SecretManager\V1\AccessSecretVersionRequest;
use Google\Cloud\SecretManager\V1\AddSecretVersionRequest;
use Google\Cloud\SecretManager\V1\Client\SecretManagerServiceClient;
use Google\Cloud\SecretManager\V1\CreateSecretRequest;
use Google\Cloud\SecretManager\V1\DeleteSecretRequest;
use Google\Cloud\SecretManager\V1\DisableSecretVersionRequest;
use Google\Cloud\SecretManager\V1\GetSecretRequest;
use Google\Cloud\SecretManager\V1\ListSecretVersionsRequest;
use Google\Cloud\SecretManager\V1\Replication;
use Google\Cloud\SecretManager\V1\Replication\Automatic;
use Google\Cloud\SecretManager\V1\Secret;
use Google\Cloud\SecretManager\V1\SecretPayload;
use Google\Cloud\SecretManager\V1\SecretVersion;
use PHPUnit\Framework\Attributes\DataProvider;

final class SecretManagerTest extends CompatTestCase
{
    #[DataProvider('transports')]
    public function testSecretLifecycle(string $transport): void
    {
        $client = new SecretManagerServiceClient(self::emulatorOptions($transport));
        $secretId = self::uniqueName('php-secret');
        $secret = $client->createSecret(new CreateSecretRequest([
            'parent' => SecretManagerServiceClient::projectName(self::projectId()),
            'secret_id' => $secretId,
            'secret' => new Secret([
                'replication' => new Replication(['automatic' => new Automatic()]),
                'labels' => ['suite' => 'php'],
            ]),
        ]))->getName();
        $this->assertSame(SecretManagerServiceClient::secretName(self::projectId(), $secretId), $secret);
        $labels = $client->getSecret(new GetSecretRequest(['name' => $secret]))->getLabels();
        $this->assertSame(['suite' => 'php'], iterator_to_array($labels));

        foreach (['first', "\x00\xffsecond"] as $data) {
            $client->addSecretVersion(new AddSecretVersionRequest([
                'parent' => $secret,
                'payload' => new SecretPayload(['data' => $data]),
            ]));
        }
        $latest = new AccessSecretVersionRequest(['name' => "$secret/versions/latest"]);
        $this->assertSame("\x00\xffsecond", $client->accessSecretVersion($latest)->getPayload()?->getData());
        $versions = $client->listSecretVersions(new ListSecretVersionsRequest(['parent' => $secret, 'page_size' => 1]));
        $names = [];
        foreach ($versions->iterateAllElements() as $version) {
            $this->assertInstanceOf(SecretVersion::class, $version);
            $names[] = basename($version->getName());
        }
        // In any order: Google Cloud lists the newest first, floci-gcp the oldest.
        $this->assertEqualsCanonicalizing(['1', '2'], $names);

        $client->disableSecretVersion(new DisableSecretVersionRequest(['name' => "$secret/versions/2"]));
        $this->assertStatus('FAILED_PRECONDITION', fn () => $client->accessSecretVersion($latest));
        $client->deleteSecret(new DeleteSecretRequest(['name' => $secret]));
        $this->assertStatus('NOT_FOUND', fn () => $client->getSecret(new GetSecretRequest(['name' => $secret])));
    }

    private function assertStatus(string $status, callable $call): void
    {
        try {
            $call();
        } catch (ApiException $e) {
            $this->assertSame($status, $e->getStatus());
            return;
        }
        $this->fail("expected $status");
    }
}
