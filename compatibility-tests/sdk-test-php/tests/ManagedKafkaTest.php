<?php

declare(strict_types=1);

namespace Floci\Gcp\Compat;

use Google\Cloud\ManagedKafka\V1\Client\ManagedKafkaClient;
use Google\Cloud\ManagedKafka\V1\Cluster\State;
use Google\Cloud\ManagedKafka\V1\CreateTopicRequest;
use Google\Cloud\ManagedKafka\V1\DeleteClusterRequest;
use Google\Cloud\ManagedKafka\V1\DeleteTopicRequest;
use Google\Cloud\ManagedKafka\V1\GetClusterRequest;
use Google\Cloud\ManagedKafka\V1\ListTopicsRequest;
use Google\Cloud\ManagedKafka\V1\Topic;
use GuzzleHttp\Client;

final class ManagedKafkaTest extends CompatTestCase
{
    public function testClusterWithATopic(): void
    {
        $client = new ManagedKafkaClient(self::emulatorOptions('rest'));
        $parent = ManagedKafkaClient::locationName(self::projectId(), 'us-central1');
        $id = self::uniqueName('php-kafka');
        $name = "$parent/clusters/$id";
        $get = new GetClusterRequest(['name' => $name]);

        self::createCluster($parent, $id);
        try {
            for ($i = 0; $i < 180 && $client->getCluster($get)->getState() === State::CREATING; $i++) {
                sleep(1);
            }
            $this->assertSame(State::ACTIVE, $client->getCluster($get)->getState());

            $topic = $client->createTopic(new CreateTopicRequest([
                'parent' => $name,
                'topic_id' => 'events',
                'topic' => new Topic(['partition_count' => 3, 'replication_factor' => 1]),
            ]));
            $this->assertSame(3, $topic->getPartitionCount());
            $list = $client->listTopics(new ListTopicsRequest(['parent' => $name]));
            $this->assertSame(["$name/topics/events"], $this->names($list));
            $client->deleteTopic(new DeleteTopicRequest(['name' => "$name/topics/events"]));
        } finally {
            $this->waitFor($client->deleteCluster(new DeleteClusterRequest(['name' => $name])));
        }
        $this->assertStatus('NOT_FOUND', fn () => $client->getCluster($get));
    }

    /** Over HTTP: the client sends the two numbers as JSON strings, as it should, and floci-gcp answers 500 to them. */
    private static function createCluster(string $parent, string $id): void
    {
        $subnet = 'projects/' . self::projectId() . '/regions/us-central1/subnetworks/default';
        (new Client())->post(self::endpoint() . "/v1/$parent/clusters", [
            'query' => ['clusterId' => $id],
            'json' => [
                'capacityConfig' => ['vcpuCount' => 3, 'memoryBytes' => 3 * 1024 ** 3],
                'gcpConfig' => ['accessConfig' => ['networkConfigs' => [['subnet' => $subnet]]]],
            ],
        ]);
    }
}
