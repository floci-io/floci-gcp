<?php

declare(strict_types=1);

namespace Floci\Gcp\Compat;

use Google\ApiCore\ApiException;
use Google\Cloud\Kms\V1\AsymmetricSignRequest;
use Google\Cloud\Kms\V1\Client\KeyManagementServiceClient;
use Google\Cloud\Kms\V1\CreateCryptoKeyRequest;
use Google\Cloud\Kms\V1\CreateKeyRingRequest;
use Google\Cloud\Kms\V1\CryptoKey;
use Google\Cloud\Kms\V1\CryptoKey\CryptoKeyPurpose;
use Google\Cloud\Kms\V1\CryptoKeyVersion\CryptoKeyVersionAlgorithm;
use Google\Cloud\Kms\V1\CryptoKeyVersionTemplate;
use Google\Cloud\Kms\V1\DecryptRequest;
use Google\Cloud\Kms\V1\Digest;
use Google\Cloud\Kms\V1\EncryptRequest;
use Google\Cloud\Kms\V1\GetPublicKeyRequest;
use Google\Cloud\Kms\V1\KeyRing;
use PHPUnit\Framework\Attributes\DataProvider;

final class KmsTest extends CompatTestCase
{
    #[DataProvider('transports')]
    public function testOnlyTheKeyThatEncryptedDecrypts(string $transport): void
    {
        $client = new KeyManagementServiceClient(self::emulatorOptions($transport));
        $keyRing = self::createKeyRing($client);
        $symmetric = ['purpose' => CryptoKeyPurpose::ENCRYPT_DECRYPT];
        $key = self::createKey($client, $keyRing, 'key', $symmetric);
        $other = self::createKey($client, $keyRing, 'other', $symmetric);
        $plaintext = "\x00\xffplaintext";

        $ciphertext = $client->encrypt(new EncryptRequest(['name' => $key, 'plaintext' => $plaintext]))
            ->getCiphertext();

        $this->assertStringNotContainsString($plaintext, $ciphertext);
        $decrypted = $client->decrypt(new DecryptRequest(['name' => $key, 'ciphertext' => $ciphertext]));
        $this->assertSame($plaintext, $decrypted->getPlaintext());
        $this->expectException(ApiException::class);
        $client->decrypt(new DecryptRequest(['name' => $other, 'ciphertext' => $ciphertext]));
    }

    #[DataProvider('transports')]
    public function testSignatureVerifiesWithThePublicKey(string $transport): void
    {
        $client = new KeyManagementServiceClient(self::emulatorOptions($transport));
        $version = self::createKey($client, self::createKeyRing($client), 'signing', [
            'purpose' => CryptoKeyPurpose::ASYMMETRIC_SIGN,
            'version_template' => new CryptoKeyVersionTemplate([
                'algorithm' => CryptoKeyVersionAlgorithm::EC_SIGN_P256_SHA256,
            ]),
        ]) . '/cryptoKeyVersions/1';

        $signature = $client->asymmetricSign(new AsymmetricSignRequest([
            'name' => $version,
            'digest' => new Digest(['sha256' => hash('sha256', 'message', true)]),
        ]))->getSignature();

        $publicKey = $client->getPublicKey(new GetPublicKeyRequest(['name' => $version]))->getPem();
        $this->assertSame(1, openssl_verify('message', $signature, $publicKey, OPENSSL_ALGO_SHA256));
        $this->assertSame(0, openssl_verify('changed', $signature, $publicKey, OPENSSL_ALGO_SHA256));
    }

    private static function createKeyRing(KeyManagementServiceClient $client): string
    {
        return $client->createKeyRing(new CreateKeyRingRequest([
            'parent' => KeyManagementServiceClient::locationName(self::projectId(), 'us-central1'),
            'key_ring_id' => self::uniqueName('php-ring'),
            'key_ring' => new KeyRing(),
        ]))->getName();
    }

    /** @param array<string, mixed> $key */
    private static function createKey(
        KeyManagementServiceClient $client,
        string $keyRing,
        string $id,
        array $key,
    ): string {
        return $client->createCryptoKey(new CreateCryptoKeyRequest([
            'parent' => $keyRing,
            'crypto_key_id' => $id,
            'crypto_key' => new CryptoKey($key),
        ]))->getName();
    }
}
