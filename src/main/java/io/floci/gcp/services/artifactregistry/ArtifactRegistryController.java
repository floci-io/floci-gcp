package io.floci.gcp.services.artifactregistry;

import com.google.iam.v1.SetIamPolicyRequest;
import com.google.iam.v1.TestIamPermissionsRequest;
import com.google.protobuf.MessageOrBuilder;
import io.floci.gcp.core.common.MediaTypes;
import io.floci.gcp.core.common.ProtoJson;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

/**
 * The Artifact Registry v1 REST routes. The ID and mask are read by their JSON name or, as Terraform sends the ID,
 * their proto name.
 */
@Path("/v1/projects/{project}/locations/{location}/repositories")
@ApplicationScoped
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class ArtifactRegistryController {

    private final ArtifactRegistryService service;

    @Inject
    public ArtifactRegistryController(ArtifactRegistryService service) {
        this.service = service;
    }

    @POST
    public Response createRepository(@PathParam("project") String project,
                                     @PathParam("location") String location,
                                     @QueryParam("repositoryId") String repositoryId,
                                     @QueryParam("repository_id") String protoRepositoryId,
                                     String body) {
        return json(service.createRepository(project, location, either(repositoryId, protoRepositoryId), body));
    }

    @GET
    public Response listRepositories(@PathParam("project") String project,
                                     @PathParam("location") String location,
                                     @QueryParam("pageSize") @DefaultValue("0") int pageSize,
                                     @QueryParam("pageToken") String pageToken,
                                     @QueryParam("filter") String filter,
                                     @QueryParam("orderBy") String orderBy) {
        return json(service.listRepositories(project, location, pageSize, pageToken, filter, orderBy));
    }

    @GET
    @Path("/{repository}")
    public Response getRepository(@PathParam("project") String project,
                                  @PathParam("location") String location,
                                  @PathParam("repository") String repository) {
        return json(service.getRepository(name(project, location, repository)));
    }

    @PATCH
    @Path("/{repository}")
    public Response updateRepository(@PathParam("project") String project,
                                     @PathParam("location") String location,
                                     @PathParam("repository") String repository,
                                     @QueryParam("updateMask") String updateMask,
                                     @QueryParam("update_mask") String protoUpdateMask,
                                     String body) {
        return json(service.updateRepository(name(project, location, repository), body,
                either(updateMask, protoUpdateMask)));
    }

    @DELETE
    @Path("/{repository}")
    public Response deleteRepository(@PathParam("project") String project,
                                     @PathParam("location") String location,
                                     @PathParam("repository") String repository) {
        return json(service.deleteRepository(name(project, location, repository)));
    }

    @GET
    @Path("/{repository}/dockerImages")
    public Response listDockerImages(@PathParam("project") String project,
                                     @PathParam("location") String location,
                                     @PathParam("repository") String repository,
                                     @QueryParam("pageSize") @DefaultValue("0") int pageSize,
                                     @QueryParam("pageToken") String pageToken,
                                     @QueryParam("orderBy") String orderBy) {
        return json(service.listDockerImages(name(project, location, repository), pageSize, pageToken, orderBy));
    }

    @GET
    @Path("/{repository}/dockerImages/{image: .+}")
    public Response getDockerImage(@PathParam("project") String project,
                                   @PathParam("location") String location,
                                   @PathParam("repository") String repository,
                                   @PathParam("image") String image) {
        return json(service.getDockerImage(name(project, location, repository), image));
    }

    // A GET here, unlike most Google APIs, whose getIamPolicy is a POST.
    @GET
    @Path("/{repository}:getIamPolicy")
    public Response getIamPolicy(@PathParam("project") String project,
                                 @PathParam("location") String location,
                                 @PathParam("repository") String repository) {
        return json(service.getIamPolicy(name(project, location, repository)));
    }

    @POST
    @Path("/{repository}:setIamPolicy")
    public Response setIamPolicy(@PathParam("project") String project,
                                 @PathParam("location") String location,
                                 @PathParam("repository") String repository,
                                 String body) {
        return json(service.setIamPolicy(name(project, location, repository),
                ProtoJson.merge(body, SetIamPolicyRequest.newBuilder()).build()));
    }

    @POST
    @Path("/{repository}:testIamPermissions")
    public Response testIamPermissions(@PathParam("project") String project,
                                       @PathParam("location") String location,
                                       @PathParam("repository") String repository,
                                       String body) {
        return json(service.testIamPermissions(name(project, location, repository),
                ProtoJson.merge(body, TestIamPermissionsRequest.newBuilder()).build().getPermissionsList()));
    }

    private static String either(String jsonName, String protoName) {
        return jsonName != null ? jsonName : protoName;
    }

    private static Response json(MessageOrBuilder message) {
        return Response.ok(ProtoJson.print(message), MediaType.APPLICATION_JSON).build();
    }

    private static String name(String project, String location, String repository) {
        return "projects/" + project + "/locations/" + location + "/repositories/" + repository;
    }
}
