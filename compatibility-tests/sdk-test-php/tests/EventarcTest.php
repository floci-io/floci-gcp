<?php

declare(strict_types=1);

namespace Floci\Gcp\Compat;

use Google\Cloud\Eventarc\V1\Client\EventarcClient;
use Google\Cloud\Eventarc\V1\CloudRun;
use Google\Cloud\Eventarc\V1\CreateTriggerRequest;
use Google\Cloud\Eventarc\V1\DeleteTriggerRequest;
use Google\Cloud\Eventarc\V1\Destination;
use Google\Cloud\Eventarc\V1\EventFilter;
use Google\Cloud\Eventarc\V1\GetTriggerRequest;
use Google\Cloud\Eventarc\V1\ListTriggersRequest;
use Google\Cloud\Eventarc\V1\Trigger;
use Google\Cloud\Eventarc\V1\UpdateTriggerRequest;
use Google\Protobuf\FieldMask;

final class EventarcTest extends CompatTestCase
{
    public function testTriggerLifecycle(): void
    {
        $client = new EventarcClient(self::emulatorOptions('rest'));
        $parent = EventarcClient::locationName(self::projectId(), 'us-central1');
        $id = self::uniqueName('php-trigger');
        $name = "$parent/triggers/$id";

        $created = $this->resultOf($client->createTrigger(new CreateTriggerRequest([
            'parent' => $parent,
            'trigger_id' => $id,
            'trigger' => new Trigger([
                'destination' => new Destination([
                    'cloud_run' => new CloudRun(['service' => 'hello', 'region' => 'us-central1']),
                ]),
                'event_filters' => [new EventFilter([
                    'attribute' => 'type',
                    'value' => 'google.cloud.pubsub.topic.v1.messagePublished',
                ])],
                'service_account' => 'before@example.iam.gserviceaccount.com',
            ]),
        ])), Trigger::class);
        $this->assertSame($name, $created->getName());
        $this->assertSame('hello', $created->getDestination()?->getCloudRun()?->getService());

        $this->resultOf($client->updateTrigger(new UpdateTriggerRequest([
            'trigger' => new Trigger([
                'name' => $name,
                'service_account' => 'after@example.iam.gserviceaccount.com',
            ]),
            'update_mask' => new FieldMask(['paths' => ['service_account']]),
        ])), Trigger::class);
        $get = new GetTriggerRequest(['name' => $name]);
        $this->assertSame('after@example.iam.gserviceaccount.com', $client->getTrigger($get)->getServiceAccount());
        $this->assertCount(1, $client->getTrigger($get)->getEventFilters());
        $list = $client->listTriggers(new ListTriggersRequest(['parent' => $parent]));
        $this->assertContains($name, $this->names($list));

        $this->waitFor($client->deleteTrigger(new DeleteTriggerRequest(['name' => $name])));
        $this->assertStatus('NOT_FOUND', fn () => $client->getTrigger($get));
    }
}
