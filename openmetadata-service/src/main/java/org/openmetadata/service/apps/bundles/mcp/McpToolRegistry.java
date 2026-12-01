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

package org.openmetadata.service.apps.bundles.mcp;

import static org.openmetadata.common.utils.CommonUtil.nullOrEmpty;

import java.util.List;
import java.util.Set;
import java.util.function.BiPredicate;
import org.openmetadata.schema.api.configuration.MCPConfiguration;
import org.openmetadata.schema.api.mcp.MCPToolStatus;

/**
 * Metadata of the tools the MCP server registered at startup, before read-only mode or disabled
 * tools are applied, so the settings endpoints and administration UI can inspect every tool and its
 * effective availability. It lives here because the MCP module depends on this one, not the other
 * way round. See ADR:2026-11-05-mcp-admins-can-disable-single-tools.
 */
public final class McpToolRegistry {

  public record ToolDescriptor(
      String name, String title, String description, boolean readOnly, boolean destructive) {}

  private static volatile List<ToolDescriptor> tools = List.of();
  private static volatile BiPredicate<String, MCPConfiguration> offeredToolFilter =
      McpToolRegistry::defaultOfferedByAllowlist;

  private McpToolRegistry() {}

  public static void setTools(final List<ToolDescriptor> descriptors) {
    setTools(descriptors, null);
  }

  public static void setTools(
      final List<ToolDescriptor> descriptors,
      final BiPredicate<String, MCPConfiguration> allowlistFilter) {
    tools = List.copyOf(descriptors);
    offeredToolFilter =
        allowlistFilter == null ? McpToolRegistry::defaultOfferedByAllowlist : allowlistFilter;
  }

  public static void setToolNames(final List<String> names) {
    setTools(
        names.stream().map(name -> new ToolDescriptor(name, name, "", false, false)).toList(),
        null);
  }

  public static List<String> getToolNames() {
    return tools.stream().map(ToolDescriptor::name).toList();
  }

  public static List<MCPToolStatus> getToolStatuses(final MCPConfiguration configuration) {
    final boolean isReadOnlyMode =
        configuration != null && Boolean.TRUE.equals(configuration.getReadOnly());
    final Set<String> disabledTools =
        configuration == null || configuration.getDisabledTools() == null
            ? Set.of()
            : configuration.getDisabledTools();
    final BiPredicate<String, MCPConfiguration> allowlist = offeredToolFilter;
    return tools.stream()
        .filter(tool -> allowlist.test(tool.name(), configuration))
        .map(tool -> toStatus(tool, isReadOnlyMode, disabledTools))
        .toList();
  }

  private static boolean defaultOfferedByAllowlist(
      final String toolName, final MCPConfiguration config) {
    final Set<String> offered = config == null ? null : config.getOfferedTools();
    return nullOrEmpty(offered) || offered.contains(toolName);
  }

  private static MCPToolStatus toStatus(
      final ToolDescriptor tool, final boolean isReadOnlyMode, final Set<String> disabledTools) {
    final boolean isEnabled =
        (!isReadOnlyMode || tool.readOnly()) && !disabledTools.contains(tool.name());
    return new MCPToolStatus()
        .withName(tool.name())
        .withTitle(tool.title())
        .withDescription(tool.description())
        .withReadOnly(tool.readOnly())
        .withDestructive(tool.destructive())
        .withEnabled(isEnabled);
  }
}
