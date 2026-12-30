<?php

declare(strict_types=1);

namespace Floci\Gcp\Compat;

use Grpc\ChannelCredentials;
use PHPUnit\Framework\TestCase;
use RuntimeException;

abstract class CompatTestCase extends TestCase
{
    /**
     * The clients use gRPC with the grpc extension and REST without it, so both are tested.
     *
     * @return array<string, array{string}>
     */
    public static function transports(): array
    {
        return ['gRPC' => ['grpc'], 'REST' => ['rest']];
    }

    protected static function endpoint(): string
    {
        return rtrim(self::env('FLOCI_GCP_ENDPOINT'), '/');
    }

    protected static function projectId(): string
    {
        return self::env('FLOCI_GCP_PROJECT');
    }

    protected static function uniqueName(string $prefix): string
    {
        return $prefix . '-' . bin2hex(random_bytes(6));
    }

    /**
     * Options for the clients that have no emulator variable: plain HTTP and no credentials.
     *
     * @return array<string, mixed>
     */
    protected static function emulatorOptions(string $transport): array
    {
        return [
            'apiEndpoint' => preg_replace('#^https?://#', '', self::endpoint()),
            'transport' => $transport,
            // Undocumented, but what the SDK sets itself for the clients that have a variable.
            'hasEmulator' => true,
            'transportConfig' => ['grpc' => ['stubOpts' => ['credentials' => ChannelCredentials::createInsecure()]]],
        ];
    }

    private static function env(string $name): string
    {
        return getenv($name) ?: throw new RuntimeException("$name is not set");
    }
}
