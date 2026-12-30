<?php

declare(strict_types=1);

namespace Floci\Gcp\Compat;

use Google\Cloud\Iam\Credentials\V1\Client\IAMCredentialsClient;
use Google\Cloud\Iam\Credentials\V1\GenerateAccessTokenRequest;
use Google\Cloud\Iam\Credentials\V1\SignJwtRequest;
use GuzzleHttp\Client;

final class IamCredentialsTest extends CompatTestCase
{
    public function testServiceAccountIsImpersonated(): void
    {
        // Over HTTP: Google has no PHP library that creates service accounts.
        $id = self::uniqueName('php');
        (new Client())->post(self::endpoint() . '/v1/projects/' . self::projectId() . '/serviceAccounts', [
            'json' => ['accountId' => $id],
        ]);
        $account = sprintf('projects/-/serviceAccounts/%s@%s.iam.gserviceaccount.com', $id, self::projectId());
        $client = new IAMCredentialsClient(self::emulatorOptions('rest'));

        $token = $client->generateAccessToken(new GenerateAccessTokenRequest([
            'name' => $account,
            'scope' => ['https://www.googleapis.com/auth/cloud-platform'],
        ]));
        $this->assertNotEmpty($token->getAccessToken());
        $this->assertGreaterThan(time(), $token->getExpireTime()?->getSeconds());

        $signed = $client->signJwt(new SignJwtRequest(['name' => $account, 'payload' => '{"sub":"php"}']));
        [$header, $payload] = array_map(
            fn (string $part) => json_decode((string) base64_decode(strtr($part, '-_', '+/')), true),
            array_slice(explode('.', $signed->getSignedJwt()), 0, 2),
        );
        $this->assertSame(['sub' => 'php'], $payload);
        $this->assertEquals(['alg' => 'RS256', 'typ' => 'JWT', 'kid' => $signed->getKeyId()], $header);
    }
}
