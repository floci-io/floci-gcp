<?php

declare(strict_types=1);

namespace Floci\Gcp\Compat;

use Google\Cloud\Compute\V1\Client\NetworksClient;
use Google\Cloud\Compute\V1\Client\SubnetworksClient;
use Google\Cloud\Compute\V1\DeleteNetworkRequest;
use Google\Cloud\Compute\V1\DeleteSubnetworkRequest;
use Google\Cloud\Compute\V1\GetNetworkRequest;
use Google\Cloud\Compute\V1\GetSubnetworkRequest;
use Google\Cloud\Compute\V1\InsertNetworkRequest;
use Google\Cloud\Compute\V1\InsertSubnetworkRequest;
use Google\Cloud\Compute\V1\ListSubnetworksRequest;
use Google\Cloud\Compute\V1\Network;
use Google\Cloud\Compute\V1\Subnetwork;

final class ComputeTest extends CompatTestCase
{
    public function testNetworkWithASubnetwork(): void
    {
        $networks = new NetworksClient(self::emulatorOptions('rest'));
        $subnetworks = new SubnetworksClient(self::emulatorOptions('rest'));
        $project = self::projectId();
        $name = self::uniqueName('php-net');
        $region = ['project' => $project, 'region' => 'us-central1'];

        $this->waitFor($networks->insert(new InsertNetworkRequest([
            'project' => $project,
            'network_resource' => new Network(['name' => $name, 'auto_create_subnetworks' => false]),
        ])));
        $getNetwork = new GetNetworkRequest(['project' => $project, 'network' => $name]);
        $network = $networks->get($getNetwork);
        $this->assertFalse($network->getAutoCreateSubnetworks());

        $this->waitFor($subnetworks->insert(new InsertSubnetworkRequest($region + [
            'subnetwork_resource' => new Subnetwork([
                'name' => $name,
                'network' => $network->getSelfLink(),
                'ip_cidr_range' => '10.10.0.0/24',
            ]),
        ])));
        $subnetwork = $subnetworks->get(new GetSubnetworkRequest($region + ['subnetwork' => $name]));
        $this->assertSame('10.10.0.0/24', $subnetwork->getIpCidrRange());
        $this->assertSame('10.10.0.1', $subnetwork->getGatewayAddress());
        $this->assertContains($name, $this->names($subnetworks->list(new ListSubnetworksRequest($region))));

        $this->waitFor($subnetworks->delete(new DeleteSubnetworkRequest($region + ['subnetwork' => $name])));
        $this->waitFor($networks->delete(new DeleteNetworkRequest(['project' => $project, 'network' => $name])));
        $this->assertStatus('NOT_FOUND', fn () => $networks->get($getNetwork));
    }
}
