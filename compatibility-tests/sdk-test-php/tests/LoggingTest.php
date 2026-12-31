<?php

declare(strict_types=1);

namespace Floci\Gcp\Compat;

use Google\ApiCore\InsecureCredentialsWrapper;
use Google\Cloud\Logging\Entry;
use Google\Cloud\Logging\Logger;
use Google\Cloud\Logging\LoggingClient;
use PHPUnit\Framework\Attributes\DataProvider;

final class LoggingTest extends CompatTestCase
{
    #[DataProvider('transports')]
    public function testWrittenEntriesAreListedAndDeleted(string $transport): void
    {
        $client = new LoggingClient(self::emulatorOptions($transport) + [
            'projectId' => self::projectId(),
            'credentials' => new InsecureCredentialsWrapper(),
        ]);
        $logger = $client->logger(self::uniqueName('php-log'));
        $logger->write('all good', ['severity' => Logger::INFO]);
        $logger->write(['event' => 'failed', 'attempt' => 2], [
            'severity' => Logger::ERROR,
            'labels' => ['suite' => 'php'],
        ]);

        $this->assertCount(2, iterator_to_array($logger->entries(['pageSize' => 1]), false));
        $errors = array_map(
            fn (Entry $entry) => $entry->info(),
            iterator_to_array($logger->entries(['filter' => 'severity >= WARNING']), false),
        );
        $this->assertCount(1, $errors);
        $this->assertEquals(['event' => 'failed', 'attempt' => 2], $errors[0]['jsonPayload']);
        $this->assertSame(['suite' => 'php'], $errors[0]['labels']);

        $logger->delete();
        $this->assertSame([], iterator_to_array($logger->entries(), false));
    }
}
