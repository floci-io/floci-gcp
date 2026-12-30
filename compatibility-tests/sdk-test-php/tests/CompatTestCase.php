<?php

declare(strict_types=1);

namespace Floci\Gcp\Compat;

use Google\ApiCore\ApiException;
use Google\ApiCore\OperationResponse;
use Google\ApiCore\PagedListResponse;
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
        $options = [
            'apiEndpoint' => preg_replace('#^https?://#', '', self::endpoint()),
            'transport' => $transport,
            // Undocumented, but what the SDK sets itself for the clients that have a variable.
            'hasEmulator' => true,
        ];
        if ($transport === 'grpc') {
            $options['transportConfig'] = [
                'grpc' => ['stubOpts' => ['credentials' => ChannelCredentials::createInsecure()]],
            ];
        }
        return $options;
    }

    protected function assertStatus(string $status, callable $call): void
    {
        try {
            $call();
        } catch (ApiException $e) {
            $this->assertSame($status, $e->getStatus());
            return;
        }
        $this->fail("expected $status");
    }

    /** Waits for a long-running operation, which has to succeed. */
    protected function waitFor(OperationResponse $operation): void
    {
        $operation->pollUntilComplete(['initialPollDelayMillis' => 200, 'totalPollTimeoutMillis' => 180_000]);
        $error = $operation->getError()?->getMessage() ?? 'not done in time';
        $this->assertTrue($operation->operationSucceeded(), $error);
    }

    /**
     * Waits for a long-running operation and returns what it made.
     *
     * @template T of object
     * @param class-string<T> $type
     * @return T
     */
    protected function resultOf(OperationResponse $operation, string $type): object
    {
        $this->waitFor($operation);
        $result = $operation->getResult();
        $this->assertInstanceOf($type, $result);
        return $result;
    }

    /** @return list<string> the names of the resources on all pages */
    protected function names(PagedListResponse $list): array
    {
        $names = [];
        foreach ($list->iterateAllElements() as $resource) {
            $this->assertIsObject($resource);
            $this->assertTrue(method_exists($resource, 'getName'));
            $name = $resource->getName();
            $this->assertIsString($name);
            $names[] = $name;
        }
        return $names;
    }

    protected static function env(string $name): string
    {
        return getenv($name) ?: throw new RuntimeException("$name is not set");
    }
}
