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
  Badge,
  Box,
  Button,
  Card,
  Dialog,
  Modal,
  ModalOverlay,
  Toggle,
  Typography,
} from '@openmetadata/ui-core-components';
import { AxiosError } from 'axios';
import { useCallback, useEffect, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { MCPToolPolicy } from '../../../../../generated/api/mcp/mcpToolPolicy';
import { MCPToolStatus } from '../../../../../generated/api/mcp/mcpToolStatus';
import {
  getMcpToolStatuses,
  updateMcpToolPolicy,
} from '../../../../../rest/mcpConfigAPI';
import {
  showErrorToast,
  showSuccessToast,
} from '../../../../../utils/ToastUtils';
import Loader from '../../../../common/Loader/Loader';
import { McpToolPreset } from './McpToolsManagement.types';
import {
  applyToolPreset,
  deriveMcpToolPolicy,
  getPendingToolChanges,
} from './McpToolsManagement.utils';

export interface McpToolsManagementProps {
  disabled?: boolean;
  isManaged?: boolean;
  offeredTools?: string[];
  savedDisabledTools?: string[];
  onFieldFocus?: (fieldName: string) => void;
  onPolicySaved?: (policy: MCPToolPolicy) => Promise<void> | void;
}

const McpToolsManagement = ({
  disabled = false,
  isManaged = false,
  offeredTools,
  savedDisabledTools = [],
  onFieldFocus,
  onPolicySaved,
}: McpToolsManagementProps) => {
  const { t } = useTranslation();
  const offeredToolsKey = useMemo(
    () => JSON.stringify(offeredTools ?? []),
    [offeredTools]
  );
  const [tools, setTools] = useState<MCPToolStatus[]>([]);
  const [savedTools, setSavedTools] = useState<MCPToolStatus[]>([]);
  const [loadingState, setLoadingState] = useState<Record<string, boolean>>({
    fetchError: false,
    hasFetched: false,
    isFetching: true,
    isSaving: false,
  });
  const [isConfirmOpen, setIsConfirmOpen] = useState<boolean>(false);

  const fetchTools = useCallback(async () => {
    setLoadingState((prev) => ({
      ...prev,
      fetchError: false,
      isFetching: true,
    }));
    try {
      const fetchedTools = await getMcpToolStatuses();
      setTools(fetchedTools);
      setSavedTools(fetchedTools);
      setLoadingState((prev) => ({
        ...prev,
        fetchError: false,
        hasFetched: true,
        isFetching: false,
      }));
    } catch (error) {
      setLoadingState((prev) => ({
        ...prev,
        fetchError: true,
        hasFetched: false,
        isFetching: false,
      }));
      showErrorToast(error as AxiosError);
    }
  }, []);

  useEffect(() => {
    void fetchTools();
  }, [fetchTools, offeredToolsKey]);

  const handleConfirmSave = useCallback(async () => {
    setLoadingState((prev) => ({ ...prev, isSaving: true }));
    try {
      const payload = deriveMcpToolPolicy(tools, savedDisabledTools);
      const savedPolicy = await updateMcpToolPolicy(payload);
      setIsConfirmOpen(false);
      try {
        const refreshedTools = await getMcpToolStatuses();
        setTools(refreshedTools);
        setSavedTools(refreshedTools);
      } catch {
        setSavedTools(tools);
      }
      await onPolicySaved?.(savedPolicy);
      showSuccessToast(
        t('message.entity-saved-successfully', {
          entity: t('label.tool-plural'),
        })
      );
    } catch (error) {
      setIsConfirmOpen(false);
      showErrorToast(error as AxiosError);
    } finally {
      setLoadingState((prev) => ({ ...prev, isSaving: false }));
    }
  }, [onPolicySaved, savedDisabledTools, t, tools]);

  const handleToolToggle = useCallback(
    (toolName: string, enabled: boolean) => {
      onFieldFocus?.('disabledTools');
      setTools((currentTools) =>
        currentTools.map((tool) =>
          tool.name === toolName ? { ...tool, enabled } : tool
        )
      );
    },
    [onFieldFocus]
  );

  const handlePreset = useCallback(
    (preset: McpToolPreset) => {
      onFieldFocus?.(preset === 'readOnly' ? 'readOnly' : 'disabledTools');
      setTools((currentTools) => applyToolPreset(currentTools, preset));
    },
    [onFieldFocus]
  );

  const closeConfirmDialog = useCallback(() => {
    if (!loadingState.isSaving) {
      setIsConfirmOpen(false);
    }
  }, [loadingState.isSaving]);

  const pendingChanges = useMemo(
    () => getPendingToolChanges(tools, savedTools),
    [savedTools, tools]
  );

  const isActionDisabled =
    disabled || isManaged || loadingState.isSaving || !loadingState.hasFetched;

  return (
    <Card data-testid="mcp-tools-management" variant="outlined">
      <Card.Header
        extra={
          <Box className="tw:flex-wrap tw:justify-end" gap={2}>
            <Button
              color="secondary"
              data-testid="mcp-tools-enable-all"
              isDisabled={isActionDisabled}
              size="sm"
              onClick={() => handlePreset('all')}>
              {t('label.enable-all')}
            </Button>
            <Button
              color="secondary"
              data-testid="mcp-tools-read-only"
              isDisabled={isActionDisabled}
              size="sm"
              onClick={() => handlePreset('readOnly')}>
              {t('label.read-only')}
            </Button>
            <Button
              color="secondary"
              data-testid="mcp-tools-disable-all"
              isDisabled={isActionDisabled}
              size="sm"
              onClick={() => handlePreset('none')}>
              {t('label.disable-all')}
            </Button>
            <Button
              color="primary"
              data-testid="mcp-tools-save"
              isDisabled={isActionDisabled || pendingChanges.length === 0}
              size="sm"
              onClick={() => setIsConfirmOpen(true)}>
              {t('label.save')}
            </Button>
          </Box>
        }
        subtitle={t('message.mcp-tools-management-description')}
        title={t('label.tool-plural')}
      />
      <Card.Content>
        {loadingState.fetchError ? (
          <Box direction="col" gap={3}>
            <Typography role="alert">
              {t('message.mcp-tools-load-error')}
            </Typography>
            <Box align="start">
              <Button
                color="secondary"
                data-testid="mcp-tools-retry"
                onClick={() => void fetchTools()}>
                {t('label.retry')}
              </Button>
            </Box>
          </Box>
        ) : null}
        {!loadingState.fetchError && loadingState.isFetching && <Loader />}
        {!loadingState.fetchError && !loadingState.isFetching && (
          <div className="tw:divide-y tw:divide-secondary">
            {tools.map((tool) => (
              <div
                className="tw:flex tw:items-start tw:justify-between tw:gap-6 tw:py-4"
                data-testid={`mcp-tool-${tool.name}`}
                key={tool.name}>
                <Box className="tw:min-w-0" direction="col" gap={1}>
                  <Box align="center" className="tw:flex-wrap" gap={2}>
                    <Typography size="text-sm" weight="semibold">
                      {tool.title}
                    </Typography>
                    <Badge
                      color={tool.readOnly ? 'success' : 'warning'}
                      size="sm"
                      type="pill-color">
                      {tool.readOnly ? t('label.read-only') : t('label.write')}
                    </Badge>
                    {tool.destructive && (
                      <Badge color="error" size="sm" type="pill-color">
                        {t('label.destructive')}
                      </Badge>
                    )}
                  </Box>
                  <Typography color="secondary" size="text-sm">
                    {tool.description}
                  </Typography>
                  <code className="tw:block tw:text-xs tw:text-quaternary">
                    {tool.name}
                  </code>
                </Box>
                <Toggle
                  aria-label={tool.title}
                  data-testid={`mcp-tool-toggle-${tool.name}`}
                  isDisabled={isActionDisabled}
                  isSelected={tool.enabled}
                  onChange={(enabled) => handleToolToggle(tool.name, enabled)}
                />
              </div>
            ))}
          </div>
        )}
      </Card.Content>

      <ModalOverlay
        isDismissable={!loadingState.isSaving}
        isOpen={isConfirmOpen}
        onOpenChange={(open) => !open && closeConfirmDialog()}>
        <Modal>
          <Dialog
            data-testid="mcp-tools-confirm-modal"
            dividers="scroll"
            onClose={closeConfirmDialog}>
            <Dialog.Header title={t('message.are-you-sure')} />
            <Dialog.Content>
              <Box direction="col" gap={3}>
                <Typography color="secondary" size="text-sm">
                  {t('message.confirm-mcp-tools-save-description')}
                </Typography>
                <Box direction="col" gap={2}>
                  {pendingChanges.map((tool) => (
                    <Box align="center" justify="between" key={tool.name}>
                      <Typography size="text-sm" weight="medium">
                        {tool.title}
                      </Typography>
                      <Badge
                        color={tool.enabled ? 'success' : 'error'}
                        size="sm"
                        type="pill-color">
                        {tool.enabled
                          ? t('label.enabled')
                          : t('label.disabled')}
                      </Badge>
                    </Box>
                  ))}
                </Box>
              </Box>
            </Dialog.Content>
            <Dialog.Footer>
              <Button
                color="secondary"
                data-testid="mcp-tools-confirm-cancel"
                isDisabled={loadingState.isSaving}
                onClick={closeConfirmDialog}>
                {t('label.cancel')}
              </Button>
              <Button
                color="primary"
                data-testid="mcp-tools-confirm-save"
                isDisabled={loadingState.isSaving}
                isLoading={loadingState.isSaving}
                onClick={() => void handleConfirmSave()}>
                {t('label.confirm')}
              </Button>
            </Dialog.Footer>
          </Dialog>
        </Modal>
      </ModalOverlay>
    </Card>
  );
};

export default McpToolsManagement;
