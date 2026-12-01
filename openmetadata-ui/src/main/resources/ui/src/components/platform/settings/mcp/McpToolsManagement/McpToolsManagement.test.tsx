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

import {
  act,
  fireEvent,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import { AxiosError } from 'axios';
import { MCPToolStatus } from '../../../../../generated/api/mcp/mcpToolStatus';
import {
  getMcpToolStatuses,
  updateMcpToolPolicy,
} from '../../../../../rest/mcpConfigAPI';
import {
  showErrorToast,
  showSuccessToast,
} from '../../../../../utils/ToastUtils';
import McpToolsManagement, {
  McpToolsManagementProps,
} from './McpToolsManagement';

jest.mock('react-i18next', () => ({
  useTranslation: () => ({ t: (key: string) => key }),
}));

jest.mock('../../../../../rest/mcpConfigAPI', () => ({
  getMcpToolStatuses: jest.fn(),
  updateMcpToolPolicy: jest.fn(),
}));

jest.mock('../../../../../utils/ToastUtils', () => ({
  showErrorToast: jest.fn(),
  showSuccessToast: jest.fn(),
}));

jest.mock('../../../../common/Loader/Loader', () =>
  jest.fn().mockImplementation(() => <div data-testid="loader" />)
);

const mockGetMcpToolStatuses = getMcpToolStatuses as jest.Mock;
const mockUpdateMcpToolPolicy = updateMcpToolPolicy as jest.Mock;

const catalogTools: MCPToolStatus[] = [
  {
    description: 'Search OpenMetadata',
    destructive: false,
    enabled: true,
    name: 'search_metadata',
    readOnly: true,
    title: 'Search Metadata',
  },
  {
    description: 'Patch an entity',
    destructive: true,
    enabled: false,
    name: 'patch_entity',
    readOnly: false,
    title: 'Patch Entity',
  },
];

const allToolsEnabled = catalogTools.map((tool) => ({
  ...tool,
  enabled: true,
}));

const allToolsDisabled = catalogTools.map((tool) => ({
  ...tool,
  enabled: false,
}));

const deferred = <T,>() => {
  let resolve!: (value: T) => void;
  let reject!: (reason: AxiosError) => void;
  const promise = new Promise<T>((complete, fail) => {
    resolve = complete;
    reject = fail;
  });

  return { promise, reject, resolve };
};

const renderComponent = async (props: McpToolsManagementProps = {}) => {
  await act(async () => {
    render(<McpToolsManagement {...props} />);
  });
};

const openConfirmModal = async () => {
  await act(async () => {
    fireEvent.click(screen.getByTestId('mcp-tools-save'));
  });
  await screen.findByTestId('mcp-tools-confirm-modal');
};

const confirmSave = async () => {
  await act(async () => {
    fireEvent.click(screen.getByTestId('mcp-tools-confirm-save'));
  });
};

describe('McpToolsManagement', () => {
  beforeEach(() => {
    jest.clearAllMocks();
    mockGetMcpToolStatuses.mockResolvedValue(catalogTools);
    mockUpdateMcpToolPolicy.mockImplementation((policy) =>
      Promise.resolve(policy)
    );
  });

  it('renders read-only, write, and destructive badges and disables controls while locked', async () => {
    await renderComponent({ disabled: true });

    expect(await screen.findByText('Search Metadata')).toBeInTheDocument();
    expect(screen.getByText('label.destructive')).toBeInTheDocument();

    [
      'mcp-tools-enable-all',
      'mcp-tools-read-only',
      'mcp-tools-disable-all',
      'mcp-tools-save',
    ].forEach((testId) => expect(screen.getByTestId(testId)).toBeDisabled());

    catalogTools.forEach((tool) =>
      expect(screen.getByRole('switch', { name: tool.title })).toBeDisabled()
    );
  });

  it('shows a loader until the initial tool statuses resolve', async () => {
    const request = deferred<MCPToolStatus[]>();
    mockGetMcpToolStatuses.mockReturnValueOnce(request.promise);
    await renderComponent();

    expect(screen.getByTestId('loader')).toBeInTheDocument();
    expect(screen.getByTestId('mcp-tools-enable-all')).toBeDisabled();

    await act(async () => request.resolve(catalogTools));

    expect(screen.queryByTestId('loader')).toBeNull();
    expect(screen.getByTestId('mcp-tools-enable-all')).toBeEnabled();
  });

  it('shows an error alert and retry button when initial fetch fails, then recovers on retry', async () => {
    const error = { response: { status: 500 } } as AxiosError;
    mockGetMcpToolStatuses
      .mockRejectedValueOnce(error)
      .mockResolvedValueOnce(catalogTools);

    await renderComponent();

    expect(showErrorToast).toHaveBeenCalledWith(error);
    expect(screen.getByRole('alert')).toHaveTextContent(
      'message.mcp-tools-load-error'
    );
    expect(screen.getByTestId('mcp-tools-enable-all')).toBeDisabled();

    await act(async () => {
      fireEvent.click(screen.getByTestId('mcp-tools-retry'));
    });

    expect(await screen.findByText('Search Metadata')).toBeInTheDocument();
    expect(screen.getByTestId('mcp-tools-enable-all')).toBeEnabled();
  });

  it('toggles locally without persisting, then writes and notifies onPolicySaved once confirmed', async () => {
    const onPolicySaved = jest.fn();
    await renderComponent({ onPolicySaved });

    expect(await screen.findByText('Patch Entity')).toBeInTheDocument();
    expect(screen.getByTestId('mcp-tools-save')).toBeDisabled();

    fireEvent.click(screen.getByRole('switch', { name: 'Patch Entity' }));

    expect(mockUpdateMcpToolPolicy).not.toHaveBeenCalled();
    expect(screen.getByTestId('mcp-tools-save')).toBeEnabled();

    mockGetMcpToolStatuses.mockResolvedValueOnce(allToolsEnabled);
    await openConfirmModal();
    await confirmSave();

    await waitFor(() =>
      expect(mockUpdateMcpToolPolicy).toHaveBeenCalledWith({
        disabledTools: [],
        readOnly: false,
      })
    );

    expect(onPolicySaved).toHaveBeenCalledWith({
      disabledTools: [],
      readOnly: false,
    });
    expect(showSuccessToast).toHaveBeenCalled();
  });

  it('keeps controls active and avoids a contradictory error toast if post-save status refresh fails', async () => {
    await renderComponent();

    fireEvent.click(screen.getByRole('switch', { name: 'Patch Entity' }));
    mockGetMcpToolStatuses.mockRejectedValueOnce({
      response: { status: 500 },
    } as AxiosError);

    await openConfirmModal();
    await confirmSave();

    await waitFor(() => expect(showSuccessToast).toHaveBeenCalledTimes(1));

    expect(showErrorToast).not.toHaveBeenCalled();
    expect(screen.getByTestId('mcp-tools-enable-all')).toBeEnabled();
    expect(screen.getByTestId('mcp-tools-save')).toBeDisabled();
  });

  it.each([
    {
      buttonTestId: 'mcp-tools-enable-all',
      expectedPolicy: { disabledTools: [], readOnly: false },
      nextServerState: allToolsEnabled,
    },
    {
      buttonTestId: 'mcp-tools-read-only',
      expectedPolicy: { disabledTools: [], readOnly: true },
      initialState: allToolsEnabled,
      nextServerState: catalogTools,
    },
    {
      buttonTestId: 'mcp-tools-disable-all',
      expectedPolicy: {
        disabledTools: ['patch_entity', 'search_metadata'],
        readOnly: true,
      },
      nextServerState: allToolsDisabled,
    },
  ])(
    'prefills toggles for $buttonTestId locally and persists only on confirmation',
    async ({ buttonTestId, expectedPolicy, initialState, nextServerState }) => {
      if (initialState) {
        mockGetMcpToolStatuses.mockResolvedValueOnce(initialState);
      }
      await renderComponent();

      await act(async () => {
        fireEvent.click(screen.getByTestId(buttonTestId));
      });

      expect(mockUpdateMcpToolPolicy).not.toHaveBeenCalled();

      mockGetMcpToolStatuses.mockResolvedValueOnce(nextServerState);
      await openConfirmModal();
      await confirmSave();

      await waitFor(() =>
        expect(mockUpdateMcpToolPolicy).toHaveBeenCalledWith(expectedPolicy)
      );
    }
  );

  it('retains the local draft without calling the API when confirmation is canceled', async () => {
    await renderComponent();

    await act(async () => {
      fireEvent.click(screen.getByTestId('mcp-tools-disable-all'));
    });
    await openConfirmModal();

    const dialog = screen.getByTestId('mcp-tools-confirm-modal');

    expect(within(dialog).getByText('Search Metadata')).toBeInTheDocument();
    expect(within(dialog).queryByText('Patch Entity')).toBeNull();

    await act(async () => {
      fireEvent.click(screen.getByTestId('mcp-tools-confirm-cancel'));
    });

    expect(mockUpdateMcpToolPolicy).not.toHaveBeenCalled();
    expect(
      screen.getByRole('switch', { name: 'Search Metadata' })
    ).not.toBeChecked();
    expect(screen.getByTestId('mcp-tools-save')).toBeEnabled();
  });

  it('keeps the draft and reports an error toast if saving the policy fails', async () => {
    const error = { response: { status: 412 } } as AxiosError;
    mockUpdateMcpToolPolicy.mockRejectedValueOnce(error);
    await renderComponent();

    await act(async () => {
      fireEvent.click(screen.getByTestId('mcp-tools-disable-all'));
    });
    await openConfirmModal();
    await confirmSave();

    await waitFor(() => expect(showErrorToast).toHaveBeenCalledWith(error));

    expect(showSuccessToast).not.toHaveBeenCalled();
    expect(screen.getByTestId('mcp-tools-save')).toBeEnabled();
  });
});
