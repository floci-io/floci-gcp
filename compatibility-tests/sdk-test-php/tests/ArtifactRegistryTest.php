<?php

declare(strict_types=1);

namespace Floci\Gcp\Compat;

use Google\Cloud\ArtifactRegistry\V1\Client\ArtifactRegistryClient;
use Google\Cloud\ArtifactRegistry\V1\CreateRepositoryRequest;
use Google\Cloud\ArtifactRegistry\V1\DeleteRepositoryRequest;
use Google\Cloud\ArtifactRegistry\V1\GetRepositoryRequest;
use Google\Cloud\ArtifactRegistry\V1\ListRepositoriesRequest;
use Google\Cloud\ArtifactRegistry\V1\Repository;
use Google\Cloud\ArtifactRegistry\V1\Repository\Format;
use Google\Cloud\ArtifactRegistry\V1\UpdateRepositoryRequest;
use Google\Protobuf\FieldMask;

final class ArtifactRegistryTest extends CompatTestCase
{
    public function testRepositoryLifecycle(): void
    {
        $client = new ArtifactRegistryClient(self::emulatorOptions('rest'));
        $parent = ArtifactRegistryClient::locationName(self::projectId(), 'us-central1');
        $id = self::uniqueName('php-repo');
        $name = "$parent/repositories/$id";

        $created = $this->resultOf($client->createRepository(new CreateRepositoryRequest([
            'parent' => $parent,
            'repository_id' => $id,
            'repository' => new Repository(['format' => Format::DOCKER, 'description' => 'before']),
        ])), Repository::class);
        $this->assertSame($name, $created->getName());
        $this->assertSame(Format::DOCKER, $created->getFormat());

        $client->updateRepository(new UpdateRepositoryRequest([
            'repository' => new Repository(['name' => $name, 'description' => 'after']),
            'update_mask' => new FieldMask(['paths' => ['description']]),
        ]));
        $get = new GetRepositoryRequest(['name' => $name]);
        $this->assertSame('after', $client->getRepository($get)->getDescription());
        $list = $client->listRepositories(new ListRepositoriesRequest(['parent' => $parent]));
        $this->assertContains($name, $this->names($list));

        $this->waitFor($client->deleteRepository(new DeleteRepositoryRequest(['name' => $name])));
        $this->assertStatus('NOT_FOUND', fn () => $client->getRepository($get));
    }
}
