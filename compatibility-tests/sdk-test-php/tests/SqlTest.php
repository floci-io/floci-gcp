<?php

declare(strict_types=1);

namespace Floci\Gcp\Compat;

use Google\Cloud\Sql\V1\Client\SqlDatabasesServiceClient;
use Google\Cloud\Sql\V1\Client\SqlInstancesServiceClient;
use Google\Cloud\Sql\V1\Client\SqlUsersServiceClient;
use Google\Cloud\Sql\V1\Database;
use Google\Cloud\Sql\V1\DatabaseInstance;
use Google\Cloud\Sql\V1\DatabaseInstance\SqlInstanceState;
use Google\Cloud\Sql\V1\Operation;
use Google\Cloud\Sql\V1\Settings;
use Google\Cloud\Sql\V1\SqlDatabasesInsertRequest;
use Google\Cloud\Sql\V1\SqlDatabasesListRequest;
use Google\Cloud\Sql\V1\SqlDatabaseVersion;
use Google\Cloud\Sql\V1\SqlInstancesDeleteRequest;
use Google\Cloud\Sql\V1\SqlInstancesGetRequest;
use Google\Cloud\Sql\V1\SqlInstancesInsertRequest;
use Google\Cloud\Sql\V1\SqlUsersInsertRequest;
use Google\Cloud\Sql\V1\SqlUsersListRequest;
use Google\Cloud\Sql\V1\User;

final class SqlTest extends CompatTestCase
{
    public function testInstanceWithADatabaseAndAUser(): void
    {
        $instances = new SqlInstancesServiceClient(self::emulatorOptions('rest'));
        $databases = new SqlDatabasesServiceClient(self::emulatorOptions('rest'));
        $users = new SqlUsersServiceClient(self::emulatorOptions('rest'));
        $id = self::uniqueName('php-sql');
        $target = ['project' => self::projectId(), 'instance' => $id];

        $this->assertDone($instances->insert(new SqlInstancesInsertRequest([
            'project' => self::projectId(),
            'body' => new DatabaseInstance([
                'name' => $id,
                'region' => 'us-central1',
                'database_version' => SqlDatabaseVersion::POSTGRES_16,
                'settings' => new Settings(['tier' => 'db-custom-1-3840']),
            ]),
        ])));
        try {
            $instance = $instances->get(new SqlInstancesGetRequest($target));
            $this->assertSame(SqlInstanceState::RUNNABLE, $instance->getState());
            $this->assertSame(self::projectId() . ":us-central1:$id", $instance->getConnectionName());

            $database = new Database(['name' => 'app']);
            $this->assertDone($databases->insert(new SqlDatabasesInsertRequest($target + ['body' => $database])));
            $list = $databases->list(new SqlDatabasesListRequest($target))->getItems();
            $names = array_map(fn (Database $database) => $database->getName(), iterator_to_array($list));
            $this->assertContains('app', $names);

            $user = new User(['name' => 'ada', 'password' => 'secret']);
            $this->assertDone($users->insert(new SqlUsersInsertRequest($target + ['body' => $user])));
            $list = $users->list(new SqlUsersListRequest($target))->getItems();
            $names = array_map(fn (User $user) => $user->getName(), iterator_to_array($list));
            $this->assertContains('ada', $names);
        } finally {
            $this->assertDone($instances->delete(new SqlInstancesDeleteRequest($target)));
        }
        $this->assertStatus('NOT_FOUND', fn () => $instances->get(new SqlInstancesGetRequest($target)));
    }

    /** Cloud SQL has an operation of its own, and floci-gcp answers when it is done. */
    private function assertDone(Operation $operation): void
    {
        $this->assertSame(Operation\SqlOperationStatus::DONE, $operation->getStatus());
        $this->assertNull($operation->getError());
    }
}
