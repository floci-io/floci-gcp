package tests

import (
	"context"
	"errors"
	"net/http"
	"strconv"
	"testing"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	dns "google.golang.org/api/dns/v1"
	"google.golang.org/api/googleapi"
	"google.golang.org/api/option"
)

func newDNSService(t *testing.T) *dns.Service {
	t.Helper()
	svc, err := dns.NewService(context.Background(),
		option.WithEndpoint(iamEndpoint()+"/"), option.WithoutAuthentication())
	require.NoError(t, err)
	return svc
}

// Follows the calls the external-dns Google provider and the external-dns-operator e2e helper make:
// the zone is created and listed by name, then addressed by its numeric id.
func TestCloudDNSZoneLifecycleByNumericID(t *testing.T) {
	svc := newDNSService(t)
	project := iamProject()
	name := uniqueName("go-zone")
	dnsName := name + ".example.com."

	zone, err := svc.ManagedZones.Create(project, &dns.ManagedZone{
		Name: name, DnsName: dnsName, Description: "created by sdk-test-go",
	}).Do()
	require.NoError(t, err)
	require.NotZero(t, zone.Id)
	assert.Equal(t, "public", zone.Visibility)
	assert.Len(t, zone.NameServers, 4)
	assert.Nil(t, zone.PeeringConfig)
	zoneID := strconv.FormatUint(zone.Id, 10)

	var listed []string
	require.NoError(t, svc.ManagedZones.List(project).Pages(context.Background(),
		func(page *dns.ManagedZonesListResponse) error {
			for _, z := range page.ManagedZones {
				listed = append(listed, z.Name)
			}
			return nil
		}))
	assert.Contains(t, listed, name)

	byName, err := svc.ManagedZones.Get(project, name).Do()
	require.NoError(t, err)
	assert.Equal(t, zone.Id, byName.Id)

	a := &dns.ResourceRecordSet{Name: "www." + dnsName, Type: "A", Ttl: 300, Rrdatas: []string{"10.0.0.1"}}
	txt := &dns.ResourceRecordSet{Name: "txt." + dnsName, Type: "TXT", Ttl: 300,
		Rrdatas: []string{"\"heritage=external-dns,external-dns/owner=go\""}}
	change, err := svc.Changes.Create(project, name, &dns.Change{Additions: []*dns.ResourceRecordSet{a, txt}}).Do()
	require.NoError(t, err)
	assert.Equal(t, "1", change.Id)

	_, err = svc.Changes.Create(project, name, &dns.Change{Additions: []*dns.ResourceRecordSet{a}}).Do()
	var apiErr *googleapi.Error
	require.True(t, errors.As(err, &apiErr))
	assert.Equal(t, http.StatusConflict, apiErr.Code)
	require.NotEmpty(t, apiErr.Errors)
	assert.Equal(t, "alreadyExists", apiErr.Errors[0].Reason)

	updated := &dns.ResourceRecordSet{Name: a.Name, Type: "A", Ttl: 60, Rrdatas: []string{"10.0.0.2"}}
	_, err = svc.Changes.Create(project, name, &dns.Change{
		Deletions: []*dns.ResourceRecordSet{a}, Additions: []*dns.ResourceRecordSet{updated},
	}).Do()
	require.NoError(t, err)

	_, err = svc.Changes.Create(project, name, &dns.Change{Deletions: []*dns.ResourceRecordSet{a}}).Do()
	require.True(t, errors.As(err, &apiErr))
	assert.Equal(t, http.StatusPreconditionFailed, apiErr.Code)

	err = svc.ManagedZones.Delete(project, zoneID).Do()
	require.True(t, errors.As(err, &apiErr))
	assert.Equal(t, http.StatusBadRequest, apiErr.Code)
	assert.Equal(t, "containerNotEmpty", apiErr.Errors[0].Reason)

	var leftovers []*dns.ResourceRecordSet
	types := map[string]string{}
	require.NoError(t, svc.ResourceRecordSets.List(project, zoneID).MaxResults(2).Pages(context.Background(),
		func(page *dns.ResourceRecordSetsListResponse) error {
			for _, set := range page.Rrsets {
				types[set.Name+" "+set.Type] = set.Rrdatas[0]
				if set.Type != "NS" && set.Type != "SOA" {
					leftovers = append(leftovers, set)
				}
			}
			return nil
		}))
	assert.Len(t, types, 4)
	assert.Equal(t, "10.0.0.2", types[a.Name+" A"])
	require.Len(t, leftovers, 2)

	_, err = svc.Changes.Create(project, zoneID, &dns.Change{Deletions: leftovers}).Do()
	require.NoError(t, err)
	require.NoError(t, svc.ManagedZones.Delete(project, zoneID).Do())

	_, err = svc.ManagedZones.Get(project, name).Do()
	require.True(t, errors.As(err, &apiErr))
	assert.Equal(t, http.StatusNotFound, apiErr.Code)
}

// The per-record "rrsets" calls that Terraform and newer gcloud releases use instead of changes.
func TestCloudDNSRecordSetCRUD(t *testing.T) {
	svc := newDNSService(t)
	project := iamProject()
	name := uniqueName("go-rrset")
	dnsName := name + ".example.com."

	_, err := svc.ManagedZones.Create(project, &dns.ManagedZone{
		Name: name, DnsName: dnsName, Description: "created by sdk-test-go",
	}).Do()
	require.NoError(t, err)

	record := "app." + dnsName
	created, err := svc.ResourceRecordSets.Create(project, name, &dns.ResourceRecordSet{
		Name: record, Type: "CNAME", Ttl: 300, Rrdatas: []string{"target.example.com."},
	}).Do()
	require.NoError(t, err)
	assert.Equal(t, "dns#resourceRecordSet", created.Kind)

	patched, err := svc.ResourceRecordSets.Patch(project, name, record, "CNAME", &dns.ResourceRecordSet{
		Name: record, Type: "CNAME", Ttl: 120, Rrdatas: []string{"other.example.com."},
	}).Do()
	require.NoError(t, err)
	assert.Equal(t, int64(120), patched.Ttl)

	got, err := svc.ResourceRecordSets.Get(project, name, record, "CNAME").Do()
	require.NoError(t, err)
	assert.Equal(t, []string{"other.example.com."}, got.Rrdatas)

	_, err = svc.ResourceRecordSets.Delete(project, name, record, "CNAME").Do()
	require.NoError(t, err)
	_, err = svc.ResourceRecordSets.Get(project, name, record, "CNAME").Do()
	var apiErr *googleapi.Error
	require.True(t, errors.As(err, &apiErr))
	assert.Equal(t, http.StatusNotFound, apiErr.Code)

	op, err := svc.ManagedZones.Patch(project, name, &dns.ManagedZone{
		Description: "patched", Labels: map[string]string{"suite": "go"},
	}).Do()
	require.NoError(t, err)
	fetched, err := svc.ManagedZoneOperations.Get(project, name, op.Id).Do()
	require.NoError(t, err)
	assert.Equal(t, "done", fetched.Status)

	require.NoError(t, svc.ManagedZones.Delete(project, name).Do())
}
