<?php

declare(strict_types=1);

namespace Floci\Gcp\Compat;

use Google\Cloud\Run\V2\Client\RevisionsClient;
use Google\Cloud\Run\V2\Client\ServicesClient;
use Google\Cloud\Run\V2\Container;
use Google\Cloud\Run\V2\ContainerPort;
use Google\Cloud\Run\V2\CreateServiceRequest;
use Google\Cloud\Run\V2\DeleteServiceRequest;
use Google\Cloud\Run\V2\GetServiceRequest;
use Google\Cloud\Run\V2\ListRevisionsRequest;
use Google\Cloud\Run\V2\ListServicesRequest;
use Google\Cloud\Run\V2\RevisionTemplate;
use Google\Cloud\Run\V2\Service;

final class RunTest extends CompatTestCase
{
    public function testServiceLifecycle(): void
    {
        $services = new ServicesClient(self::emulatorOptions('rest'));
        $revisions = new RevisionsClient(self::emulatorOptions('rest'));
        $parent = ServicesClient::locationName(self::projectId(), 'us-central1');
        $id = self::uniqueName('php-run');
        $name = "$parent/services/$id";

        $created = $this->resultOf($services->createService(new CreateServiceRequest([
            'parent' => $parent,
            'service_id' => $id,
            'service' => new Service(['template' => new RevisionTemplate(['containers' => [new Container([
                'image' => 'nginx:alpine',
                'ports' => [new ContainerPort(['container_port' => 80])],
            ])]])]),
        ])), Service::class);
        try {
            $this->assertSame($name, $created->getName());
            $this->assertStringContainsString($id, $created->getUri());

            $list = $services->listServices(new ListServicesRequest(['parent' => $parent]));
            $this->assertContains($name, $this->names($list));
            $list = $revisions->listRevisions(new ListRevisionsRequest(['parent' => $name]));
            $this->assertSame([$created->getLatestReadyRevision()], $this->names($list));
        } finally {
            $this->waitFor($services->deleteService(new DeleteServiceRequest(['name' => $name])));
        }
        $this->assertStatus('NOT_FOUND', fn () => $services->getService(new GetServiceRequest(['name' => $name])));
    }
}
