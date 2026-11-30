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

package org.openmetadata.service.mcp;

import static org.openmetadata.common.utils.CommonUtil.listOrEmpty;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.common.annotations.VisibleForTesting;
import jakarta.json.JsonException;
import jakarta.json.JsonPatch;
import jakarta.json.JsonValue;
import jakarta.validation.ConstraintViolation;
import jakarta.ws.rs.BadRequestException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;
import org.openmetadata.schema.api.configuration.MCPConfiguration;
import org.openmetadata.schema.api.mcp.MCPToolPolicy;
import org.openmetadata.schema.settings.SettingsType;
import org.openmetadata.schema.type.ChangeEvent;
import org.openmetadata.schema.utils.JsonUtils;
import org.openmetadata.service.Entity;
import org.openmetadata.service.config.source.SettingsChangeAnnouncer;
import org.openmetadata.service.config.source.SettingsChangeWatcher;
import org.openmetadata.service.config.source.SettingsWriteGuard;
import org.openmetadata.service.exception.EntityNotFoundException;
import org.openmetadata.service.exception.PreconditionFailedException;
import org.openmetadata.service.jdbi3.AccessControlDAOs.ChangeEventDAO;
import org.openmetadata.service.jdbi3.SystemTokenDAOs.SystemDAO;
import org.openmetadata.service.resources.settings.SettingsCache;
import org.openmetadata.service.security.auth.SecurityConfigurationManager;
import org.openmetadata.service.util.ValidatorUtil;

/**
 * Persists {@code mcpConfiguration} with compare-and-set writes, {@link SettingsWriteGuard}
 * enforcement, and transactional {@link ChangeEvent} auditing so concurrent server settings and
 * tool-control updates cannot overwrite each other. See
 * ADR:2026-11-25-mcp-configuration-writes-are-cas-guarded-and-audited.
 */
public final class McpConfigurationStore {
  private static final String CONFIG_KEY = SettingsType.MCP_CONFIGURATION.value();
  private static final int MAX_WRITE_ATTEMPTS = 5;
  private static final String CONCURRENT_CHANGE_MESSAGE =
      "MCP configuration changed concurrently; please retry the update";
  private final Jdbi jdbi;

  public McpConfigurationStore(final Jdbi jdbi) {
    this.jdbi = jdbi;
  }

  public static McpConfigurationStore create() {
    return new McpConfigurationStore(Entity.getJdbi());
  }

  public static void validateConfiguration(final MCPConfiguration candidate) {
    if (candidate == null) {
      throw new BadRequestException("MCP configuration must not be null.");
    }
    final Set<ConstraintViolation<MCPConfiguration>> violations =
        ValidatorUtil.VALIDATOR.validate(candidate);
    if (!violations.isEmpty()) {
      final String details =
          violations.stream()
              .map(violation -> violation.getPropertyPath() + " " + violation.getMessage())
              .sorted()
              .collect(Collectors.joining(", "));
      throw new BadRequestException("Invalid MCP configuration: " + details);
    }
    validateAndNormalizeDisabledTools(candidate.getDisabledTools());
    if (candidate.getBaseUrl() != null && !candidate.getBaseUrl().isEmpty()) {
      try {
        final URI uri = new URI(candidate.getBaseUrl());
        if (uri.getScheme() == null || !uri.getScheme().matches("https?")) {
          throw new BadRequestException("baseUrl must use HTTP or HTTPS scheme");
        }
      } catch (URISyntaxException e) {
        throw new BadRequestException("Invalid baseUrl: " + e.getMessage(), e);
      }
    }
    for (final String origin : listOrEmpty(candidate.getAllowedOrigins())) {
      if (origin == null || origin.isBlank()) {
        throw new BadRequestException("allowedOrigins entries must not be blank");
      }
      if (origin.contains("*") && !origin.equals("*")) {
        throw new BadRequestException(
            "Wildcard origins must be exactly '*', not partial wildcards like '" + origin + "'");
      }
      if (!origin.equals("*")) {
        try {
          new URI(origin);
        } catch (URISyntaxException e) {
          throw new BadRequestException(
              "Invalid origin URL '" + origin + "': " + e.getMessage(), e);
        }
      }
    }
  }

  public MCPConfiguration read() {
    final String json = readJson();
    return json == null ? null : JsonUtils.readValue(json, MCPConfiguration.class);
  }

  public MCPConfiguration readEffective() {
    final MCPConfiguration stored = read();
    return stored != null ? stored : SecurityConfigurationManager.getCurrentMcpConfig();
  }

  public MCPToolPolicy updateToolPolicy(final MCPToolPolicy toolPolicy, final String updatedBy) {
    final Set<String> normalizedDisabled =
        validateAndNormalizeDisabledTools(toolPolicy.getDisabledTools());
    final boolean isReadOnly = Boolean.TRUE.equals(toolPolicy.getReadOnly());
    final MCPConfiguration saved =
        update(
            persisted ->
                JsonUtils.convertValue(persisted, MCPConfiguration.class)
                    .withReadOnly(isReadOnly)
                    .withDisabledTools(normalizedDisabled),
            updatedBy,
            true);
    return new MCPToolPolicy()
        .withReadOnly(Boolean.TRUE.equals(saved.getReadOnly()))
        .withDisabledTools(normalizeToolSet(saved.getDisabledTools()));
  }

  public MCPConfiguration updateConfiguration(
      final MCPConfiguration requested, final String updatedBy) {
    return updateConfiguration(JsonUtils.valueToTree(requested), requested, updatedBy);
  }

  public MCPConfiguration updateConfiguration(
      final JsonNode requestNode, final MCPConfiguration requested, final String updatedBy) {
    validateConfiguration(requested);
    final boolean includesReadOnly = requestNode != null && requestNode.hasNonNull("readOnly");
    final boolean includesDisabledTools = hasNonNullField(requestNode, "disabledTools");
    final boolean includesOfferedTools = hasNonNullField(requestNode, "offeredTools");
    final boolean includesExtensions = hasNonNullField(requestNode, "extensions");
    final Set<String> explicitDisabledTools =
        includesDisabledTools
            ? validateAndNormalizeDisabledTools(requested.getDisabledTools())
            : Set.of();
    final MCPConfiguration baseline = currentOrDefault(readJson());
    return update(
        persisted ->
            mergeConfigurationAttempt(
                baseline,
                persisted,
                requested,
                includesReadOnly,
                includesDisabledTools,
                includesOfferedTools,
                includesExtensions,
                explicitDisabledTools),
        updatedBy,
        true);
  }

  public MCPConfiguration replaceViaSettingsApi(
      final MCPConfiguration requested, final String updatedBy) {
    validateConfiguration(requested);
    final Set<String> normalizedDisabled =
        validateAndNormalizeDisabledTools(requested.getDisabledTools());
    final MCPConfiguration normalized =
        JsonUtils.convertValue(requested, MCPConfiguration.class)
            .withDisabledTools(normalizedDisabled);
    return update(persisted -> normalized, updatedBy, false);
  }

  public MCPConfiguration patchViaSettingsApi(final JsonPatch patch, final String updatedBy) {
    MCPConfiguration result = null;
    for (int attempt = 0; attempt < MAX_WRITE_ATTEMPTS && result == null; attempt++) {
      final String currentJson = readJson();
      if (currentJson == null) {
        throw EntityNotFoundException.byName(CONFIG_KEY);
      }
      final JsonValue patched;
      try {
        patched = JsonUtils.applyPatch(JsonUtils.readValue(currentJson, Object.class), patch);
      } catch (JsonException | IllegalArgumentException e) {
        throw new BadRequestException("Invalid JSON Patch: " + e.getMessage(), e);
      }
      final MCPConfiguration candidate;
      try {
        candidate = JsonUtils.readValue(patched.toString(), MCPConfiguration.class);
      } catch (IllegalArgumentException e) {
        throw new BadRequestException(
            "The patched mcpConfiguration is invalid: " + e.getMessage(), e);
      }
      validateConfiguration(candidate);
      candidate.setDisabledTools(validateAndNormalizeDisabledTools(candidate.getDisabledTools()));
      assertDeploymentFieldsWritable(currentJson, candidate);
      final MCPConfiguration current = currentOrDefault(currentJson);
      if (current.equals(candidate)) {
        result = candidate;
      } else if (write(currentJson, candidate, updatedBy)) {
        notifySettingUpdated(false);
        result = candidate;
      }
    }
    if (result == null) {
      throw new PreconditionFailedException(CONCURRENT_CHANGE_MESSAGE);
    }
    return result;
  }

  public void replaceIfCurrent(
      final MCPConfiguration updated, final String expectedJson, final String updatedBy) {
    validateConfiguration(updated);
    final Set<String> normalizedDisabled =
        validateAndNormalizeDisabledTools(updated.getDisabledTools());
    final MCPConfiguration normalized =
        JsonUtils.convertValue(updated, MCPConfiguration.class)
            .withDisabledTools(normalizedDisabled);
    assertDeploymentFieldsWritable(expectedJson, normalized);
    final MCPConfiguration before = currentOrDefault(expectedJson);
    if (expectedJson == null || !before.equals(normalized)) {
      if (!write(expectedJson, normalized, updatedBy)) {
        throw new PreconditionFailedException(CONCURRENT_CHANGE_MESSAGE);
      }
      notifySettingUpdated(true);
    }
  }

  @VisibleForTesting
  public int writeWithAudit(
      final String configType,
      final String expectedJson,
      final String updatedJson,
      final String changeEventJson) {
    return jdbi.inTransaction(
        handle ->
            writeInTransaction(handle, configType, expectedJson, updatedJson, changeEventJson));
  }

  private static boolean hasNonNullField(final JsonNode node, final String fieldName) {
    return node != null && node.has(fieldName) && !node.get(fieldName).isNull();
  }

  private MCPConfiguration mergeConfigurationAttempt(
      final MCPConfiguration baseline,
      final MCPConfiguration persisted,
      final MCPConfiguration requested,
      final boolean includesReadOnly,
      final boolean includesDisabledTools,
      final boolean includesOfferedTools,
      final boolean includesExtensions,
      final Set<String> explicitDisabledTools) {
    if (!hasSameGeneralSettings(baseline, persisted)) {
      throw new PreconditionFailedException(CONCURRENT_CHANGE_MESSAGE);
    }
    final MCPConfiguration merged = JsonUtils.convertValue(requested, MCPConfiguration.class);
    merged.setReadOnly(
        includesReadOnly
            ? Boolean.TRUE.equals(requested.getReadOnly())
            : Boolean.TRUE.equals(persisted.getReadOnly()));
    merged.setDisabledTools(
        includesDisabledTools
            ? new LinkedHashSet<>(explicitDisabledTools)
            : normalizeToolSet(persisted.getDisabledTools()));
    if (!includesOfferedTools && persisted.getOfferedTools() != null) {
      merged.setOfferedTools(normalizeToolSet(persisted.getOfferedTools()));
    }
    if (!includesExtensions && persisted.getExtensions() != null) {
      merged.setExtensions(new LinkedHashMap<String, Object>(persisted.getExtensions()));
    }
    return merged;
  }

  private static boolean hasSameGeneralSettings(
      final MCPConfiguration left, final MCPConfiguration right) {
    return Objects.equals(withoutToolControls(left), withoutToolControls(right));
  }

  private static MCPConfiguration withoutToolControls(final MCPConfiguration source) {
    return JsonUtils.convertValue(source, MCPConfiguration.class)
        .withReadOnly(false)
        .withDisabledTools(Set.of());
  }

  private static Set<String> validateAndNormalizeDisabledTools(final Set<String> disabledTools) {
    final Set<String> normalized = new LinkedHashSet<>();
    if (disabledTools != null) {
      for (final String toolName : disabledTools) {
        if (toolName == null || toolName.isBlank()) {
          throw new BadRequestException("disabledTools entries must be non-blank tool names.");
        }
        normalized.add(toolName);
      }
    }
    return normalized;
  }

  private static Set<String> normalizeToolSet(final Set<String> toolNames) {
    final Set<String> normalized = new LinkedHashSet<>();
    if (toolNames != null) {
      toolNames.stream().filter(Objects::nonNull).forEach(normalized::add);
    }
    return normalized;
  }

  private int writeInTransaction(
      final Handle handle,
      final String configType,
      final String expectedJson,
      final String updatedJson,
      final String changeEventJson) {
    final SystemDAO systemDao = handle.attach(SystemDAO.class);
    final ChangeEventDAO eventDao = handle.attach(ChangeEventDAO.class);
    final int rows =
        expectedJson == null
            ? systemDao.insertSettingsIfAbsent(configType, updatedJson, null)
            : systemDao.updateSettingsIfCurrent(configType, expectedJson, updatedJson);
    if (rows > 0) {
      eventDao.insert(changeEventJson);
    }
    return rows;
  }

  private MCPConfiguration update(
      final UnaryOperator<MCPConfiguration> change,
      final String updatedBy,
      final boolean acknowledgeLocalWrite) {
    MCPConfiguration result = null;
    for (int attempt = 0; attempt < MAX_WRITE_ATTEMPTS && result == null; attempt++) {
      result = tryUpdate(change, updatedBy, acknowledgeLocalWrite);
    }
    if (result == null) {
      throw new PreconditionFailedException(CONCURRENT_CHANGE_MESSAGE);
    }
    return result;
  }

  private MCPConfiguration tryUpdate(
      final UnaryOperator<MCPConfiguration> change,
      final String updatedBy,
      final boolean acknowledgeLocalWrite) {
    final String currentJson = readJson();
    final MCPConfiguration current = currentOrDefault(currentJson);
    final MCPConfiguration updated = change.apply(current);
    validateConfiguration(updated);
    assertDeploymentFieldsWritable(currentJson, updated);
    MCPConfiguration result = null;
    if (currentJson != null && current.equals(updated)) {
      result = updated;
    } else if (write(currentJson, updated, updatedBy)) {
      notifySettingUpdated(acknowledgeLocalWrite);
      result = updated;
    }
    return result;
  }

  private static void notifySettingUpdated(final boolean acknowledgeLocalWrite) {
    SettingsCache.invalidateSettings(CONFIG_KEY);
    // Direct MCP endpoints (/mcp/config, /mcp/tools/policy) reload the saving server immediately;
    // generic /system/settings writes leave the local write unacknowledged so SettingsChangeWatcher
    // applies and retries the reload on every server (ADR:2026-11-12-mcp-turns-off-at-request-time
    // v3).
    if (acknowledgeLocalWrite) {
      SettingsChangeWatcher.acknowledgeLocalWrite(SettingsType.MCP_CONFIGURATION);
    }
    SettingsChangeAnnouncer.announce(SettingsType.MCP_CONFIGURATION);
  }

  private static void assertDeploymentFieldsWritable(
      final String currentJson, final MCPConfiguration updated) {
    final JsonNode storedTree = currentJson == null ? null : JsonUtils.readTree(currentJson);
    SettingsWriteGuard.assertWritable(
        SettingsType.MCP_CONFIGURATION, storedTree, JsonUtils.valueToTree(updated));
  }

  private boolean write(
      final String expectedJson, final MCPConfiguration updated, final String updatedBy) {
    final MCPConfiguration before =
        expectedJson == null ? null : JsonUtils.readValue(expectedJson, MCPConfiguration.class);
    final ChangeEvent event = McpConfigurationAudit.createEvent(before, updated, updatedBy);
    return writeWithAudit(
            CONFIG_KEY, expectedJson, JsonUtils.pojoToJson(updated), JsonUtils.pojoToJson(event))
        > 0;
  }

  private String readJson() {
    return jdbi.withHandle(
        handle -> handle.attach(SystemDAO.class).getConfigJsonWithKey(CONFIG_KEY));
  }

  private static MCPConfiguration currentOrDefault(final String currentJson) {
    final MCPConfiguration fallback = SecurityConfigurationManager.getCurrentMcpConfig();
    final MCPConfiguration defaultConfig =
        fallback == null
            ? new MCPConfiguration()
            : JsonUtils.convertValue(fallback, MCPConfiguration.class);
    return currentJson == null
        ? defaultConfig
        : JsonUtils.readValue(currentJson, MCPConfiguration.class);
  }
}
