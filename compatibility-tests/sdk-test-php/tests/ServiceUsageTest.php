<?php

declare(strict_types=1);

namespace Floci\Gcp\Compat;

use Google\Cloud\ServiceUsage\V1\Client\ServiceUsageClient;
use Google\Cloud\ServiceUsage\V1\DisableServiceRequest;
use Google\Cloud\ServiceUsage\V1\EnableServiceRequest;
use Google\Cloud\ServiceUsage\V1\EnableServiceResponse;
use Google\Cloud\ServiceUsage\V1\GetServiceRequest;
use Google\Cloud\ServiceUsage\V1\ListServicesRequest;
use Google\Cloud\ServiceUsage\V1\State;

final class ServiceUsageTest extends CompatTestCase
{
    public function testServiceIsEnabledAndDisabled(): void
    {
        $client = new ServiceUsageClient(self::emulatorOptions('rest'));
        // Not the project of the other tests, which would lose Cloud Run when this one disables it.
        $project = 'projects/' . self::uniqueName('php-usage');
        $name = "$project/services/run.googleapis.com";

        $enabled = $this->resultOf(
            $client->enableService(new EnableServiceRequest(['name' => $name])),
            EnableServiceResponse::class,
        );
        $this->assertSame($name, $enabled->getService()?->getName());
        $list = $client->listServices(new ListServicesRequest(['parent' => $project, 'filter' => 'state:ENABLED']));
        $this->assertContains($name, $this->names($list));

        $this->waitFor($client->disableService(new DisableServiceRequest(['name' => $name])));
        $service = $client->getService(new GetServiceRequest(['name' => $name]));
        $this->assertSame(State::DISABLED, $service->getState());
    }
}
