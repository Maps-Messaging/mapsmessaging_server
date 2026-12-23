/*
 *
 *  Copyright [ 2026 ] MapsMessaging B.V.
 *
 *  Licensed under the Apache License, Version 2.0 with the Commons Clause
 *  (the "License"); you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at:
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *      https://commonsclause.com/
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package io.mapsmessaging.mcp;

import io.mapsmessaging.rest.auth.ResourceManagedAuthentication;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HEAD;
import jakarta.ws.rs.OPTIONS;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Response;

import java.io.IOException;

import static io.mapsmessaging.rest.api.Constants.URI_PATH;

@Path(URI_PATH + "/mcp")
@Tag(name = "Maps MCP")
public final class McpRestApi {

  @POST
  @ResourceManagedAuthentication
  @Operation(hidden = true)
  public Response post(@Context HttpServletRequest request) throws IOException {
    return McpManager.getInstance().handle("twin", request);
  }

  @GET
  @ResourceManagedAuthentication
  @Operation(hidden = true)
  public Response get(@Context HttpServletRequest request) throws IOException {
    return McpManager.getInstance().handle("twin", request);
  }

  @DELETE
  @ResourceManagedAuthentication
  @Operation(hidden = true)
  public Response delete(@Context HttpServletRequest request) throws IOException {
    return McpManager.getInstance().handle("twin", request);
  }

  @HEAD
  @ResourceManagedAuthentication
  @Operation(hidden = true)
  public Response head(@Context HttpServletRequest request) throws IOException {
    return McpManager.getInstance().handle("twin", request);
  }

  @OPTIONS
  @ResourceManagedAuthentication
  @Operation(hidden = true)
  public Response options(@Context HttpServletRequest request) throws IOException {
    return McpManager.getInstance().handle("twin", request);
  }

  @PUT
  @ResourceManagedAuthentication
  @Operation(hidden = true)
  public Response put(@Context HttpServletRequest request) throws IOException {
    return McpManager.getInstance().handle("twin", request);
  }

  @PATCH
  @ResourceManagedAuthentication
  @Operation(hidden = true)
  public Response patch(@Context HttpServletRequest request) throws IOException {
    return McpManager.getInstance().handle("twin", request);
  }

  @POST
  @Path("{provider}")
  @ResourceManagedAuthentication
  @Operation(summary = "Process a named MCP provider request", description = "Local-only, bearer-authenticated, stateless Streamable HTTP.")
  public Response postProvider(@PathParam("provider") String provider, @Context HttpServletRequest request) throws IOException {
    return McpManager.getInstance().handle(provider, request);
  }

  @GET
  @Path("{provider}")
  @ResourceManagedAuthentication
  @Operation(hidden = true)
  public Response getProvider(@PathParam("provider") String provider, @Context HttpServletRequest request) throws IOException {
    return McpManager.getInstance().handle(provider, request);
  }

  @DELETE
  @Path("{provider}")
  @ResourceManagedAuthentication
  @Operation(hidden = true)
  public Response deleteProvider(@PathParam("provider") String provider, @Context HttpServletRequest request) throws IOException {
    return McpManager.getInstance().handle(provider, request);
  }

  @HEAD
  @Path("{provider}")
  @ResourceManagedAuthentication
  @Operation(hidden = true)
  public Response headProvider(@PathParam("provider") String provider, @Context HttpServletRequest request) throws IOException {
    return McpManager.getInstance().handle(provider, request);
  }

  @OPTIONS
  @Path("{provider}")
  @ResourceManagedAuthentication
  @Operation(hidden = true)
  public Response optionsProvider(@PathParam("provider") String provider, @Context HttpServletRequest request) throws IOException {
    return McpManager.getInstance().handle(provider, request);
  }

  @PUT
  @Path("{provider}")
  @ResourceManagedAuthentication
  @Operation(hidden = true)
  public Response putProvider(@PathParam("provider") String provider, @Context HttpServletRequest request) throws IOException {
    return McpManager.getInstance().handle(provider, request);
  }

  @PATCH
  @Path("{provider}")
  @ResourceManagedAuthentication
  @Operation(hidden = true)
  public Response patchProvider(@PathParam("provider") String provider, @Context HttpServletRequest request) throws IOException {
    return McpManager.getInstance().handle(provider, request);
  }
}
