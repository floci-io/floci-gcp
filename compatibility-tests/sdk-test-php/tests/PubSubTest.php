<?php

declare(strict_types=1);

namespace Floci\Gcp\Compat;

use Google\ApiCore\InsecureCredentialsWrapper;
use Google\Cloud\Core\Exception\NotFoundException;
use Google\Cloud\PubSub\Message;
use Google\Cloud\PubSub\PubSubClient;
use PHPUnit\Framework\Attributes\DataProvider;

final class PubSubTest extends CompatTestCase
{
    #[DataProvider('transports')]
    public function testPublishedMessagesArrive(string $transport): void
    {
        $topic = self::client($transport)->createTopic(self::uniqueName('php-topic'));
        $subscription = $topic->subscribe(self::uniqueName('php-sub'));
        $ids = $topic->publishBatch([
            ['data' => "\x00\xffbytes", 'attributes' => ['source' => 'php']],
            ['attributes' => ['source' => 'no data']],
        ])['messageIds'];

        $messages = $subscription->pull(['maxMessages' => 10]);

        $received = [];
        foreach ($messages as $message) {
            $received[$message->id()] = [$message->data(), $message->attributes()];
        }
        $this->assertEquals([
            $ids[0] => ["\x00\xffbytes", ['source' => 'php']],
            $ids[1] => ['', ['source' => 'no data']],
        ], $received);
        $subscription->delete();
        $topic->delete();
    }

    #[DataProvider('transports')]
    public function testOnlyAnUnacknowledgedMessageComesBack(string $transport): void
    {
        $topic = self::client($transport)->createTopic(self::uniqueName('php-topic'));
        $subscription = $topic->subscribe(self::uniqueName('php-sub'));
        $topic->publishBatch([['data' => 'keep'], ['data' => 'return']]);

        foreach ($subscription->pull(['maxMessages' => 10]) as $message) {
            if ($message->data() === 'keep') {
                $subscription->acknowledge($message);
            } else {
                $subscription->modifyAckDeadline($message, 0);
            }
        }

        $again = $subscription->pull(['maxMessages' => 10]);
        $this->assertSame(['return'], array_map(fn (Message $message) => $message->data(), $again));
        $subscription->delete();
        $topic->delete();
    }

    #[DataProvider('transports')]
    public function testMissingTopicIsNotFound(string $transport): void
    {
        $topic = self::client($transport)->topic(self::uniqueName('php-missing'));

        $this->assertFalse($topic->exists());
        $this->expectException(NotFoundException::class);
        $topic->publish(['data' => 'lost']);
    }

    private static function client(string $transport): PubSubClient
    {
        return new PubSubClient([
            'projectId' => self::projectId(),
            'transport' => $transport,
            // The client looks for real credentials even with PUBSUB_EMULATOR_HOST set.
            'credentials' => new InsecureCredentialsWrapper(),
        ]);
    }
}
