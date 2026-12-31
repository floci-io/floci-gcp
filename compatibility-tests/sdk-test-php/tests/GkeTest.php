<?php

declare(strict_types=1);

namespace Floci\Gcp\Compat;

use Google\Cloud\Container\V1\Client\ClusterManagerClient;
use Google\Cloud\Container\V1\Cluster;
use Google\Cloud\Container\V1\CreateClusterRequest;
use Google\Cloud\Container\V1\DeleteClusterRequest;
use Google\Cloud\Container\V1\GetClusterRequest;
use Google\Cloud\Container\V1\GetOperationRequest;
use Google\Cloud\Container\V1\ListClustersRequest;
use Google\Cloud\Container\V1\Operation;
use Google\Cloud\Container\V1\Operation\Status;

final class GkeTest extends CompatTestCase
{
    private const string PARENT = 'projects/%s/locations/us-central1';
    private const int TIMEOUT_SECONDS = 180;

    private ClusterManagerClient $client;
    private string $parent;

    protected function setUp(): void
    {
        // The host decides: the paths of GKE are also those of Managed Kafka.
        $endpoint = preg_replace('#^https?://#', '', self::env('GKE_EMULATOR_ENDPOINT'));
        $this->client = new ClusterManagerClient(['apiEndpoint' => $endpoint] + self::emulatorOptions('rest'));
        $this->parent = sprintf(self::PARENT, self::projectId());
    }

    public function testClusterLifecycle(): void
    {
        $id = self::uniqueName('php-gke');
        $name = "$this->parent/clusters/$id";

        $this->waitForGke($this->client->createCluster(new CreateClusterRequest([
            'parent' => $this->parent,
            'cluster' => new Cluster(['name' => $id, 'initial_node_count' => 1]),
        ])));
        try {
            $cluster = $this->client->getCluster(new GetClusterRequest(['name' => $name]));
            $this->assertSame($id, $cluster->getName());
            $this->assertSame(Cluster\Status::RUNNING, $cluster->getStatus());
            $list = $this->client->listClusters(new ListClustersRequest(['parent' => $this->parent]));
            $names = array_map(fn (Cluster $cluster) => $cluster->getName(), iterator_to_array($list->getClusters()));
            $this->assertContains($id, $names);
        } finally {
            $this->waitForGke($this->client->deleteCluster(new DeleteClusterRequest(['name' => $name])));
        }
        $get = new GetClusterRequest(['name' => $name]);
        $this->assertStatus('NOT_FOUND', fn () => $this->client->getCluster($get));
    }

    /** GKE has an operation of its own, which the client does not wait for. */
    private function waitForGke(Operation $operation): void
    {
        $get = new GetOperationRequest(['name' => "$this->parent/operations/{$operation->getName()}"]);
        $deadline = time() + self::TIMEOUT_SECONDS;
        while ($operation->getStatus() !== Status::DONE) {
            $this->assertLessThan($deadline, time(), 'the operation is not done in time');
            sleep(1);
            $operation = $this->client->getOperation($get);
        }
        $this->assertNull($operation->getError());
    }
}
