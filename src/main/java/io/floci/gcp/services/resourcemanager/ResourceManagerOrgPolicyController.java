package io.floci.gcp.services.resourcemanager;

import io.floci.gcp.core.common.MediaTypes;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Response;

import java.util.Map;

@Path("/v1/projects")
@ApplicationScoped
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class ResourceManagerOrgPolicyController {

    private final ResourceManagerOrgPolicyService service;

    @Inject
    public ResourceManagerOrgPolicyController(ResourceManagerOrgPolicyService service) {
        this.service = service;
    }

    @POST
    @Path("/{project}:setOrgPolicy")
    public Response setOrgPolicy(@PathParam("project") String project, Map<String, Object> body) {
        return Response.ok(service.setOrgPolicy(project, body)).build();
    }

    @GET
    @Path("/{project}:setOrgPolicy")
    public Response setOrgPolicyWithGet() {
        return methodNotAllowed();
    }

    @POST
    @Path("/{project}:getOrgPolicy")
    public Response getOrgPolicy(@PathParam("project") String project, Map<String, Object> body) {
        return Response.ok(service.getOrgPolicy(project, body)).build();
    }

    @GET
    @Path("/{project}:getOrgPolicy")
    public Response getOrgPolicyWithGet() {
        return methodNotAllowed();
    }

    @POST
    @Path("/{project}:listOrgPolicies")
    public Response listOrgPolicies(@PathParam("project") String project, Map<String, Object> body) {
        return Response.ok(service.listOrgPolicies(project)).build();
    }

    @GET
    @Path("/{project}:listOrgPolicies")
    public Response listOrgPoliciesWithGet() {
        return methodNotAllowed();
    }

    @POST
    @Path("/{project}:clearOrgPolicy")
    public Response clearOrgPolicy(@PathParam("project") String project, Map<String, Object> body) {
        service.clearOrgPolicy(project, body);
        return Response.ok(Map.of()).build();
    }

    @GET
    @Path("/{project}:clearOrgPolicy")
    public Response clearOrgPolicyWithGet() {
        return methodNotAllowed();
    }

    private static Response methodNotAllowed() {
        return Response.status(Response.Status.METHOD_NOT_ALLOWED).build();
    }
}
