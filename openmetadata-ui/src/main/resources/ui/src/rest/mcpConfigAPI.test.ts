/*
 *  Copyright 2026 Collate.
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

import { MCPToolPolicy } from '../generated/api/mcp/mcpToolPolicy';
import { MCPToolStatus } from '../generated/api/mcp/mcpToolStatus';
import { MCPConfiguration } from '../generated/configuration/mcpConfiguration';
import axiosClient from './axiosClient';
import {
  getMcpClients,
  getMcpConfig,
  getMcpTools,
  getMcpToolStatuses,
  revokeMcpClient,
  revokeMcpClientTokens,
  updateMcpConfig,
  updateMcpToolPolicy,
} from './mcpConfigAPI';

jest.mock('./axiosClient');

const mockedGet = axiosClient.get as jest.MockedFunction<
  typeof axiosClient.get
>;
const mockedPut = axiosClient.put as jest.MockedFunction<
  typeof axiosClient.put
>;
const mockedDelete = axiosClient.delete as jest.MockedFunction<
  typeof axiosClient.delete
>;

const MCP_CONFIG: MCPConfiguration = {
  allowedOrigins: ['https://om.example.com'],
  baseUrl: 'https://om.example.com',
  enabled: true,
};

const MCP_TOOL: MCPToolStatus = {
  description: 'Search metadata',
  destructive: false,
  enabled: true,
  name: 'search_metadata',
  readOnly: true,
  title: 'Search Metadata',
};

const TOOL_POLICY: MCPToolPolicy = {
  disabledTools: ['patch_entity'],
  readOnly: true,
};

describe('mcpConfigAPI', () => {
  beforeEach(() => {
    jest.clearAllMocks();
  });

  it('reads and updates the MCP configuration endpoint', async () => {
    mockedGet.mockResolvedValueOnce({ data: MCP_CONFIG } as never);
    mockedPut.mockResolvedValueOnce({ data: MCP_CONFIG } as never);

    expect(await getMcpConfig()).toEqual(MCP_CONFIG);
    expect(mockedGet).toHaveBeenCalledWith('/system/mcp/config');

    expect(await updateMcpConfig(MCP_CONFIG)).toEqual(MCP_CONFIG);
    expect(mockedPut).toHaveBeenCalledWith('/system/mcp/config', MCP_CONFIG);
  });

  it('lists registered MCP tool names and rich tool statuses', async () => {
    mockedGet.mockResolvedValueOnce({ data: ['search_metadata'] } as never);
    mockedGet.mockResolvedValueOnce({ data: [MCP_TOOL] } as never);

    expect(await getMcpTools()).toEqual(['search_metadata']);
    expect(mockedGet).toHaveBeenCalledWith('/system/mcp/tools');

    expect(await getMcpToolStatuses()).toEqual([MCP_TOOL]);
    expect(mockedGet).toHaveBeenCalledWith('/system/mcp/tools/status');
  });

  it('updates MCP tool policy and propagates concurrent write conflicts', async () => {
    mockedPut.mockResolvedValueOnce({ data: TOOL_POLICY } as never);

    expect(await updateMcpToolPolicy(TOOL_POLICY)).toEqual(TOOL_POLICY);
    expect(mockedPut).toHaveBeenCalledWith(
      '/system/mcp/tools/policy',
      TOOL_POLICY
    );

    mockedPut.mockRejectedValueOnce(new Error('Precondition Failed'));

    await expect(updateMcpToolPolicy(TOOL_POLICY)).rejects.toThrow(
      'Precondition Failed'
    );
  });

  it('lists and revokes MCP OAuth clients with URL-encoded identifiers', async () => {
    mockedGet.mockResolvedValueOnce({ data: [] } as never);
    mockedDelete.mockResolvedValue({} as never);

    expect(await getMcpClients('cursor-1', 10)).toEqual([]);
    expect(mockedGet).toHaveBeenCalledWith('/mcp/clients', {
      params: { after: 'cursor-1', limit: 10 },
    });

    await revokeMcpClient('client/id');

    expect(mockedDelete).toHaveBeenCalledWith('/mcp/clients/client%2Fid');

    await revokeMcpClientTokens('client/id');

    expect(mockedDelete).toHaveBeenCalledWith(
      '/mcp/clients/client%2Fid/tokens'
    );
  });
});
