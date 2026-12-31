<?php

declare(strict_types=1);

namespace Floci\Gcp\Compat;

use Google\Cloud\Ftp\V1\Client\CloudFtpClient;
use Google\Cloud\Ftp\V1\CreateServerRequest;
use Google\Cloud\Ftp\V1\DeleteServerRequest;
use Google\Cloud\Ftp\V1\ExternalServerConfig;
use Google\Cloud\Ftp\V1\GetServerRequest;
use Google\Cloud\Ftp\V1\ListServersRequest;
use Google\Cloud\Ftp\V1\Server;
use Google\Cloud\Ftp\V1\Server\AccessType;
use Google\Cloud\Ftp\V1\Server\State;
use Google\Cloud\Ftp\V1\StopServerRequest;

final class FtpTest extends CompatTestCase
{
    public function testServerLifecycle(): void
    {
        $client = new CloudFtpClient(self::emulatorOptions('rest'));
        $parent = CloudFtpClient::locationName(self::projectId(), 'us-west1');
        $id = self::uniqueName('php-sftp');
        $name = "$parent/servers/$id";

        $created = $this->resultOf($client->createServer(new CreateServerRequest([
            'parent' => $parent,
            'server_id' => $id,
            'server' => new Server([
                'display_name' => 'php',
                'access_type' => AccessType::EXTERNAL,
                'external_config' => new ExternalServerConfig(['allowed_cidr_blocks' => ['10.0.0.0/8']]),
            ]),
        ])), Server::class);
        $this->assertSame($name, $created->getName());
        $this->assertSame(State::ACTIVE, $created->getState());
        $list = $client->listServers(new ListServersRequest(['parent' => $parent]));
        $this->assertContains($name, $this->names($list));

        $stopped = $this->resultOf($client->stopServer(new StopServerRequest(['name' => $name])), Server::class);
        $this->assertSame(State::STOPPED, $stopped->getState());
        $this->waitFor($client->deleteServer(new DeleteServerRequest(['name' => $name])));
        $this->assertStatus('NOT_FOUND', fn () => $client->getServer(new GetServerRequest(['name' => $name])));
    }
}
