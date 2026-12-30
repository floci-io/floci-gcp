<?php

declare(strict_types=1);

namespace Floci\Gcp\Compat;

use Google\Cloud\Functions\V2\BuildConfig;
use Google\Cloud\Functions\V2\Client\FunctionServiceClient;
use Google\Cloud\Functions\V2\CreateFunctionRequest;
use Google\Cloud\Functions\V2\DeleteFunctionRequest;
use Google\Cloud\Functions\V2\GetFunctionRequest;
use Google\Cloud\Functions\V2\ListFunctionsRequest;
use Google\Cloud\Functions\V2\PBFunction;
use Google\Cloud\Functions\V2\PBFunction\State;

final class FunctionsTest extends CompatTestCase
{
    public function testFunctionLifecycle(): void
    {
        $client = new FunctionServiceClient(self::emulatorOptions('rest'));
        $parent = FunctionServiceClient::locationName(self::projectId(), 'us-central1');
        $id = self::uniqueName('php-function');
        $name = "$parent/functions/$id";

        $created = $this->resultOf($client->createFunction(new CreateFunctionRequest([
            'parent' => $parent,
            'function_id' => $id,
            'function' => new PBFunction([
                'build_config' => new BuildConfig(['runtime' => 'php84', 'entry_point' => 'hello']),
            ]),
        ])), PBFunction::class);
        $this->assertSame($name, $created->getName());
        $this->assertSame(State::ACTIVE, $created->getState());

        $get = new GetFunctionRequest(['name' => $name]);
        $this->assertSame('php84', $client->getFunction($get)->getBuildConfig()?->getRuntime());
        $list = $client->listFunctions(new ListFunctionsRequest(['parent' => $parent]));
        $this->assertContains($name, $this->names($list));

        $this->waitFor($client->deleteFunction(new DeleteFunctionRequest(['name' => $name])));
        $this->assertStatus('NOT_FOUND', fn () => $client->getFunction($get));
    }
}
