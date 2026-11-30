/*
 *  Copyright 2026 Collate
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *  http://www.apache.org/licenses/LICENSE-2.0
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.openmetadata.service.resources.system;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.json.Json;
import jakarta.json.JsonPatch;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.SecurityContext;
import jakarta.ws.rs.core.UriInfo;
import java.security.Principal;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.mockito.MockedStatic;
import org.openmetadata.schema.api.configuration.MCPConfiguration;
import org.openmetadata.schema.api.mcp.MCPToolPolicy;
import org.openmetadata.schema.api.mcp.MCPToolStatus;
import org.openmetadata.schema.settings.Settings;
import org.openmetadata.schema.settings.SettingsType;
import org.openmetadata.schema.utils.JsonUtils;
import org.openmetadata.service.apps.bundles.mcp.McpToolRegistry;
import org.openmetadata.service.apps.bundles.mcp.McpToolRegistry.ToolDescriptor;
import org.openmetadata.service.exception.PreconditionFailedException;
import org.openmetadata.service.exception.SettingsManagedByEnvironmentException;
import org.openmetadata.service.exception.SystemSettingsException;
import org.openmetadata.service.mcp.McpConfigurationStore;
import org.openmetadata.service.resources.settings.SettingsCache;
import org.openmetadata.service.security.AuthorizationException;
import org.openmetadata.service.security.Authorizer;
import org.openmetadata.service.security.auth.SecurityConfigurationManager;

class SystemResourceMcpConfigurationTest {
  private static final String ADMIN = "admin";
  private static final String MCP_CONFIGURATION_KEY = SettingsType.MCP_CONFIGURATION.toString();

  private Authorizer authorizer;
  private SecurityContext securityContext;
  private McpConfigurationStore store;
  private SecurityConfigurationManager securityManager;
  private MockedStatic<McpConfigurationStore> storeFactory;
  private MockedStatic<SettingsCache> settingsCache;
  private MockedStatic<SecurityConfigurationManager> securityConfiguration;
  private SystemResource resource;

  @BeforeEach
  void setUp() {
    authorizer = mock(Authorizer.class);
    securityContext = securityContextFor(ADMIN);
    store = mock(McpConfigurationStore.class);
    securityManager = mock(SecurityConfigurationManager.class);
    storeFactory = mockStatic(McpConfigurationStore.class);
    storeFactory.when(McpConfigurationStore::create).thenReturn(store);
    settingsCache = mockStatic(SettingsCache.class);
    securityConfiguration = mockStatic(SecurityConfigurationManager.class);
    securityConfiguration
        .when(SecurityConfigurationManager::getInstance)
        .thenReturn(securityManager);
    McpToolRegistry.setTools(
        List.of(
            new ToolDescriptor("search_metadata", "Search Metadata", "Search", true, false),
            new ToolDescriptor("patch_entity", "Patch Entity", "Patch", false, true)));
    resource = new SystemResource(authorizer);
  }

  @AfterEach
  void tearDown() {
    McpToolRegistry.setTools(List.of());
    securityConfiguration.close();
    settingsCache.close();
    storeFactory.close();
  }

  @Test
  void listMcpToolStatusesReadsEffectivePolicyWithoutSideEffects() {
    when(store.readEffective()).thenReturn(new MCPConfiguration().withReadOnly(true));

    final List<MCPToolStatus> statuses = resource.listMCPToolStatuses(securityContext);

    verify(authorizer).authorizeAdmin(securityContext);
    verifyNoInteractions(securityManager);
    settingsCache.verifyNoInteractions();
    assertThat(statuses)
        .extracting(MCPToolStatus::getName, MCPToolStatus::getEnabled)
        .containsExactly(tuple("search_metadata", true), tuple("patch_entity", false));
  }

  @Test
  void updateMcpToolPolicyValidatesSavesAndReloadsSecurity() {
    final MCPToolPolicy requested =
        new MCPToolPolicy().withReadOnly(true).withDisabledTools(Set.of("search_metadata"));
    when(store.updateToolPolicy(requested, ADMIN)).thenReturn(requested);

    final MCPToolPolicy saved = resource.updateMCPToolPolicy(securityContext, requested);

    assertThat(saved).isSameAs(requested);
    final InOrder order = inOrder(authorizer, store, securityManager);
    order.verify(authorizer).authorizeAdmin(securityContext);
    order.verify(store).updateToolPolicy(requested, ADMIN);
    order.verify(securityManager).reloadSecuritySystem();
    settingsCache.verify(() -> SettingsCache.invalidateSettings(MCP_CONFIGURATION_KEY));
  }

  @Test
  void updateMcpToolPolicyRejectsNullBodyAndNonAdmins() {
    assertThatThrownBy(() -> resource.updateMCPToolPolicy(securityContext, null))
        .isInstanceOf(BadRequestException.class)
        .hasMessage("MCP tool policy must not be null.");
    verifyNoInteractions(store, securityManager);

    doThrow(new AuthorizationException("Admin only"))
        .when(authorizer)
        .authorizeAdmin(securityContext);
    assertThatThrownBy(() -> resource.updateMCPToolPolicy(securityContext, new MCPToolPolicy()))
        .isInstanceOf(AuthorizationException.class);
  }

  @Test
  void updateConfigurationSavesThroughStoreAndValidatesBeanAndUriConstraints() {
    assertThat(org.glassfish.jersey.server.model.Resource.from(SystemResource.class)).isNotNull();
    final MCPConfiguration requested = configuration("https://om.example");
    final JsonNode requestBody = JsonUtils.valueToTree(requested);
    when(store.updateConfiguration(eq(requestBody), eq(requested), eq(ADMIN)))
        .thenReturn(requested);

    final Response ok = resource.updateMCPConfigurationPayload(securityContext, requestBody);
    assertThat(ok.getStatus()).isEqualTo(Response.Status.OK.getStatusCode());
    assertThat(resource.updateMCPConfiguration(securityContext, requested).getStatus())
        .isEqualTo(Response.Status.OK.getStatusCode());
    verify(securityManager, org.mockito.Mockito.times(2)).reloadSecuritySystem();

    assertThat(resource.updateMCPConfigurationPayload(securityContext, null).getStatus())
        .isEqualTo(Response.Status.BAD_REQUEST.getStatusCode());
    assertThat(resource.updateMCPConfiguration(securityContext, null).getStatus())
        .isEqualTo(Response.Status.BAD_REQUEST.getStatusCode());

    final JsonNode belowMinResponseChars = JsonUtils.readTree("{\"maxResponseChars\":100}");
    assertThatThrownBy(
            () -> resource.updateMCPConfigurationPayload(securityContext, belowMinResponseChars))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("maxResponseChars");

    final JsonNode invalidScheme = JsonUtils.readTree("{\"baseUrl\":\"ftp://om.example\"}");
    assertThatThrownBy(() -> resource.updateMCPConfigurationPayload(securityContext, invalidScheme))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("HTTP or HTTPS");

    when(store.updateConfiguration(any(), any(), eq(ADMIN)))
        .thenThrow(new PreconditionFailedException("MCP configuration changed concurrently"));
    assertThatThrownBy(() -> resource.updateMCPConfigurationPayload(securityContext, requestBody))
        .isInstanceOf(PreconditionFailedException.class);

    when(store.updateConfiguration(any(), any(), eq(ADMIN)))
        .thenThrow(
            new SettingsManagedByEnvironmentException(
                SettingsType.MCP_CONFIGURATION, "MCP_CONFIG_SOURCE", List.of("/")));
    assertThatThrownBy(() -> resource.updateMCPConfigurationPayload(securityContext, requestBody))
        .isInstanceOf(SettingsManagedByEnvironmentException.class);
  }

  @ParameterizedTest
  @ValueSource(strings = {"mcpConfiguration", "MCPCONFIGURATION"})
  void genericSettingsWritesRouteThroughMcpConfigurationStoreAndResetRemainsUnsupported(
      String settingName) {
    final MCPConfiguration requested = configuration("https://om.example").withReadOnly(true);
    final Settings mcpSettings =
        new Settings().withConfigType(SettingsType.MCP_CONFIGURATION).withConfigValue(requested);
    when(store.replaceViaSettingsApi(eq(requested), eq(ADMIN))).thenReturn(requested);

    final Response putResponse =
        resource.createOrUpdateSetting(mock(UriInfo.class), securityContext, mcpSettings);
    assertThat(putResponse.getStatus()).isEqualTo(Response.Status.OK.getStatusCode());
    verify(store).replaceViaSettingsApi(requested, ADMIN);

    final JsonPatch patch = Json.createPatchBuilder().replace("/readOnly", false).build();
    when(store.patchViaSettingsApi(eq(patch), eq(ADMIN))).thenReturn(requested.withReadOnly(false));
    final Response patchResponse =
        resource.patch(mock(UriInfo.class), securityContext, settingName, patch);
    assertThat(patchResponse.getStatus()).isEqualTo(Response.Status.OK.getStatusCode());
    verify(store).patchViaSettingsApi(patch, ADMIN);

    final Settings invalidMaxChars =
        new Settings()
            .withConfigType(SettingsType.MCP_CONFIGURATION)
            .withConfigValue(configuration("https://om.example").withMaxResponseChars(100));
    assertThatThrownBy(
            () ->
                resource.createOrUpdateSetting(
                    mock(UriInfo.class), securityContext, invalidMaxChars))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("maxResponseChars");

    assertThatThrownBy(
            () -> resource.resetSettingToDefault(mock(UriInfo.class), securityContext, settingName))
        .isInstanceOf(SystemSettingsException.class);
  }

  private static SecurityContext securityContextFor(final String userName) {
    final Principal principal = mock(Principal.class);
    when(principal.getName()).thenReturn(userName);
    final SecurityContext context = mock(SecurityContext.class);
    when(context.getUserPrincipal()).thenReturn(principal);
    return context;
  }

  private static MCPConfiguration configuration(final String baseUrl) {
    return new MCPConfiguration().withBaseUrl(baseUrl).withAllowedOrigins(List.of(baseUrl));
  }
}
