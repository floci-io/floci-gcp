<?php

declare(strict_types=1);

namespace Floci\Gcp\Compat;

use Google\Cloud\ManagedKafka\V1\AccessConfig;
use Google\Cloud\ManagedKafka\V1\Client\ManagedKafkaClient;
use Google\Cloud\ManagedKafka\V1\Cluster;
use Google\Cloud\ManagedKafka\V1\Cluster\State;
use Google\Cloud\ManagedKafka\V1\CreateClusterRequest;
use Google\Cloud\ManagedKafka\V1\CreateTopicRequest;
use Google\Cloud\ManagedKafka\V1\DeleteClusterRequest;
use Google\Cloud\ManagedKafka\V1\DeleteTopicRequest;
use Google\Cloud\ManagedKafka\V1\GcpConfig;
use Google\Cloud\ManagedKafka\V1\GetClusterRequest;
use Google\Cloud\ManagedKafka\V1\ListTopicsRequest;
use Google\Cloud\ManagedKafka\V1\NetworkConfig;
use Google\Cloud\ManagedKafka\V1\Topic;

final class ManagedKafkaTest extends CompatTestCase
{
    public function testClusterWithATopic(): void
    {
        $client = new ManagedKafkaClient(self::emulatorOptions('rest'));
        $parent = ManagedKafkaClient::locationName(self::projectId(), 'us-central1');
        $id = self::uniqueName('php-kafka');
        $name = "$parent/clusters/$id";
        $subnet = 'projects/' . self::projectId() . '/regions/us-central1/subnetworks/default';

        $created = $this->resultOf($client->createCluster(new CreateClusterRequest([
            'parent' => $parent,
            'cluster_id' => $id,
            // Without the capacity_config that Google Cloud requires: floci-gcp answers 500 to its int64 fields,
            // which the client sends as JSON strings.
            'cluster' => new Cluster([
                'gcp_config' => new GcpConfig(['access_config' => new AccessConfig([
                    'network_configs' => [new NetworkConfig(['subnet' => $subnet])],
                ])]),
            ]),
        ])), Cluster::class);
        $this->assertSame($name, $created->getName());
        $this->assertSame(State::ACTIVE, $created->getState());

        $topic = $client->createTopic(new CreateTopicRequest([
            'parent' => $name,
            'topic_id' => 'events',
            'topic' => new Topic(['partition_count' => 3, 'replication_factor' => 1]),
        ]));
        $this->assertSame(3, $topic->getPartitionCount());
        $list = $client->listTopics(new ListTopicsRequest(['parent' => $name]));
        $this->assertSame(["$name/topics/events"], $this->names($list));

        $client->deleteTopic(new DeleteTopicRequest(['name' => "$name/topics/events"]));
        $this->waitFor($client->deleteCluster(new DeleteClusterRequest(['name' => $name])));
        $this->assertStatus('NOT_FOUND', fn () => $client->getCluster(new GetClusterRequest(['name' => $name])));
    }
}
