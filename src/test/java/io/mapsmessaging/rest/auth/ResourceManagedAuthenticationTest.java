package io.mapsmessaging.rest.auth;

import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.net.URI;

import static org.mockito.Mockito.*;

class ResourceManagedAuthenticationTest {

  @Test
  void markedMethodOwnsAuthenticationWithoutOpeningOtherMethods() throws Exception {
    BaseAuthenticationFilter filter = spy(new AuthenticationFilter());
    doNothing().when(filter).processAuthentication(any());
    ResourceInfo resource = mock(ResourceInfo.class);
    Field field = BaseAuthenticationFilter.class.getDeclaredField("resourceInfo");
    field.setAccessible(true);
    field.set(filter, resource);
    ContainerRequestContext request = mock(ContainerRequestContext.class);
    UriInfo uri = mock(UriInfo.class);
    when(request.getUriInfo()).thenReturn(uri);
    when(uri.getRequestUri()).thenReturn(URI.create("http://localhost/api/v1/mcp"));

    when(resource.getResourceMethod()).thenReturn(TestResource.class.getDeclaredMethod("managed"));
    filter.filter(request);
    verify(filter, never()).processAuthentication(request);

    when(resource.getResourceMethod()).thenReturn(TestResource.class.getDeclaredMethod("ordinary"));
    filter.filter(request);
    verify(filter).processAuthentication(request);

    when(resource.getResourceMethod()).thenReturn(null);
    filter.filter(request);
    verify(filter, times(2)).processAuthentication(request);
  }

  private static final class TestResource {
    @ResourceManagedAuthentication
    public void managed() {
    }

    public void ordinary() {
    }
  }
}
