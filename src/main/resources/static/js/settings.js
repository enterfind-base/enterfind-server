import {
    changeEmbeddingModel,
    checkSemanticSearch,
    enableSemanticSearch,
    getAbout,
    getDatabaseInfo,
    getDatabaseMaintenance,
    runDatabaseMaintenance,
    getAiSettings,
    getFaceEmbeddingModel,
    getRemoteAccessConfig,
    getSemanticSearchStatus,
    getUserSettings,
    setAiSetting,
    setFaceEmbeddingModel,
    setFaceGroupingThreshold,
    setRemoteAccessEnabled,
    setUserSetting,
    subscribeToRemoteAccessConfig,
    testAiProvider
} from './api.js';
import { checkAuthAndRedirect } from './auth.js';
import { initFooter } from './footer.js';
import { $, escapeHtml, formatDate, showAlert, showConfirm } from './util.js';

let serverEnvironment = null;
let unsubscribeRemoteAccess = null;
// The Server ID as last rendered, for the confirmation before an invite code replaces it.
let currentServerId = null;

document.addEventListener('DOMContentLoaded', async () => {
    // Auth check
    await checkAuthAndRedirect();
    initFooter();

    // About info
    try {
        const about = await getAbout();
        renderAbout(about);
    } catch (error) {
        console.error('Failed to load about info:', error);
        $('aboutLoading').innerHTML =
            '<p class="alert alert-error">Failed to load application info</p>';
    }
    try {
        renderDatabaseInfo(await getDatabaseInfo());
    } catch (error) {
        console.error('Failed to load database info:', error);
    }

    // Settings
    try {
        const [settings, aiSettings] = await Promise.all([getUserSettings(), getAiSettings()]);
        renderSettingsTable(settings);
        renderAiSettings(aiSettings);
    } catch (error) {
        console.error('Failed to load settings:', error);
        // Check if this is a permission error
        if (error.message && (error.message.includes('Insufficient permissions') || error.message.includes('permission'))) {
            showAccessDenied('You do not have permission to view settings. Admin access is required.');
        } else {
            $('settingsLoading').style.display = 'none';
            $('settingsError').style.display = 'block';
            $('settingsError').innerHTML = `<p class="alert alert-error">Failed to load settings: ${escapeHtml(error.message || 'Unknown error')}</p>`;
        }
    }

    // Semantic search card
    wireSemanticSearchCard();
    await loadSemanticSearch();

    // Face recognition model card
    try {
        await loadFaceModel();
    } catch (error) {
        console.error('Failed to load face model settings:', error);
    }
    wireFaceModelCard();

    // Test AI connection button
    $('testAiBtn').addEventListener('click', async () => {
        const btn = $('testAiBtn');
        const resultSpan = $('testAiResult');

        btn.disabled = true;
        btn.textContent = 'Testing...';
        resultSpan.textContent = '';

        try {
            const result = await testAiProvider();
            resultSpan.innerHTML = describeAiTest('Chat model', result.chat, 'the AI Helper is off')
                + '<br>' + describeAiTest('Embedding model', result.embeddings, 'the built-in model is used');
        } catch (error) {
            resultSpan.innerHTML = `<span style="color: red;">✗ Error: ${escapeHtml(error.message || 'Unknown error')}</span>`;
        } finally {
            btn.disabled = false;
            btn.textContent = 'Test Connection';
        }
    });

    // Auto-save provider when selection changes
    $('aiProviderSelect').addEventListener('change', async (event) => {
        const select = event.target;
        const resultSpan = $('saveProviderResult');

        select.disabled = true;
        resultSpan.innerHTML = '<span style="color: #999;">Saving...</span>';

        try {
            if (await chooseProvider(select.value)) {
                currentAiProvider = select.value;
                resultSpan.innerHTML = '<span style="color: green;">✓ Saved</span>';
            } else {
                select.value = currentAiProvider;
                resultSpan.textContent = 'Not changed';
            }
            setTimeout(() => { resultSpan.textContent = ''; }, 2000);
        } catch (error) {
            select.value = currentAiProvider;
            resultSpan.innerHTML = `<span style="color: red;">✗ Error: ${escapeHtml(error.message || 'Unknown error')}</span>`;
        } finally {
            updateVisibleProviderSettings(currentAiProvider);
            select.disabled = false;
        }
    });

    // Remote Access config — load initial state immediately, then subscribe for live updates
    try {
        const config = await getRemoteAccessConfig();
        renderRemoteAccessConfig(config);
    } catch (error) {
        console.error('[remoteAccess] Failed to load initial config:', error);
        $('remoteAccessLoading').innerHTML = '<p class="alert alert-error">Failed to load remote access configuration</p>';
    }

    unsubscribeRemoteAccess = subscribeToRemoteAccessConfig(
        (config) => {
            console.log('[remoteAccess] Rendering config from subscription:', config);
            renderRemoteAccessConfig(config);
        },
        (err) => console.warn('[remoteAccess] Subscription error:', err)
    );

    $('remoteAccessToggle').addEventListener('change', async (event) => {
        const checkbox = event.target;
        const prevChecked = !checkbox.checked;
        checkbox.disabled = true;
        // Never sends the invite code field: off/on must keep the Server ID, and text left in the
        // field must not be able to re-enroll the instance by accident.
        try {
            const config = await setRemoteAccessEnabled(checkbox.checked);
            renderRemoteAccessConfig(config);
        } catch (error) {
            checkbox.checked = prevChecked;
            await showAlert('Failed to update remote access: ' + (error?.message || error));
        } finally {
            checkbox.disabled = false;
        }
    });

    window.addEventListener('beforeunload', () => {
        if (unsubscribeRemoteAccess) unsubscribeRemoteAccess();
    });

    $('useInviteCodeBtn').addEventListener('click', async () => {
        const inviteCode = readInviteCode();
        if (!inviteCode) return;
        if (currentServerId) {
            const confirmed = await showConfirm(
                `If this code is accepted, it replaces Server ID ${currentServerId} and its URL, and AI `
                + 'connectors using the old URL will stop working. If it is not accepted, this instance '
                + 'keeps its current Server ID.');
            if (!confirmed) return;
        }
        const btn = $('useInviteCodeBtn');
        btn.disabled = true;
        try {
            const config = await setRemoteAccessEnabled(true, inviteCode);
            // The code is one-shot: success or failure arrives over the subscription, and a failed
            // attempt is retried by entering it again, never from here.
            $('remoteInviteCode').value = '';
            renderRemoteAccessConfig(config);
        } catch (error) {
            await showAlert('Failed to use the invite code: ' + (error?.message || error));
        } finally {
            btn.disabled = false;
        }
    });

    $('copyServerIdBtn').addEventListener('click', () => {
        const serverId = $('remoteServerId').textContent;
        if (serverId) {
            navigator.clipboard.writeText(serverId).catch(err => console.error('Copy failed:', err));
        }
    });

    $('copyMcpUrlBtn').addEventListener('click', () => {
        const url = $('remoteMcpUrl').textContent;
        if (url) {
            navigator.clipboard.writeText(url).catch(err => console.error('Copy failed:', err));
        }
    });

    $('copyChatGptUrlBtn').addEventListener('click', () => {
        const url = $('remoteChatGptUrl').textContent;
        if (url) {
            navigator.clipboard.writeText(url).catch(err => console.error('Copy failed:', err));
        }
    });
});

/** Reads the invite code field, or null when it is empty. */
function readInviteCode() {
    return $('remoteInviteCode').value.trim() || null;
}

function renderRemoteAccessConfig(config) {
    $('remoteAccessLoading').style.display = 'none';
    $('remoteAccessContent').style.display = 'block';

    $('remoteAccessToggle').checked = config.enabled;

    const status = $('remoteAccessStatus');
    if (!config.enabled) {
        status.textContent = 'Disabled';
        status.style.color = 'var(--text-muted)';
    } else if (config.isConnected) {
        status.textContent = 'Connected';
        status.style.color = 'green';
    } else {
        status.textContent = 'Disconnected';
        status.style.color = 'orange';
    }

    const msgRow = $('remoteAccessStatusMessageRow');
    if (config.statusMessage) {
        $('remoteAccessStatusMessageText').textContent = config.statusMessage;
        msgRow.style.display = '';
    } else {
        msgRow.style.display = 'none';
    }

    currentServerId = config.serverId ?? null;
    $('remoteServerId').textContent = config.serverId ?? 'Not enrolled';

    const urlRow = $('remoteAccessUrlRow');
    const mcpUrlRow = $('remoteMcpUrlRow');
    const chatGptUrlRow = $('remoteChatGptUrlRow');
    const graphiqlUrlRow = $('remoteGraphiqlUrlRow');
    if (config.enabled && serverEnvironment && config.serverId) {
        const base = `https://${config.serverId}.remote-${serverEnvironment}.enterfind.com`;
        const url = `${base}/`;
        $('remoteAccessUrl').href = url;
        $('remoteAccessUrl').textContent = url;
        urlRow.style.display = '';

        $('remoteMcpUrl').textContent = `${base}/mcp`;
        mcpUrlRow.style.display = '';

        $('remoteChatGptUrl').textContent = `${base}/openapi.json`;
        chatGptUrlRow.style.display = '';

        // GraphiQL needs an explicit path: without it Spring redirects to the local server's own address
        const graphiqlUrl = `${base}/graphiql?path=/graphql&wsPath=/graphql`;
        $('remoteGraphiqlUrl').href = graphiqlUrl;
        $('remoteGraphiqlUrl').textContent = graphiqlUrl;
        graphiqlUrlRow.style.display = '';
    } else {
        urlRow.style.display = 'none';
        mcpUrlRow.style.display = 'none';
        chatGptUrlRow.style.display = 'none';
        graphiqlUrlRow.style.display = 'none'; // remote graphiql hidden; local graphiql always visible
    }
}

function showAccessDenied(message) {
    $('errorState').style.display = 'block';
    $('errorState').textContent = message;
    $('contentContainer').style.display = 'none';
}

function renderAbout(about) {
    serverEnvironment = about.environment;
    $('aboutLoading').style.display = 'none';
    $('aboutContent').style.display = 'grid';
    const fields = [
        { label: 'Application', value: about.name },
        { label: 'Version', value: about.version },
        { label: 'Description', value: about.description },
        { label: 'Environment', value: about.environment }
    ];
    $('aboutContent').innerHTML = fields.map(f => `
        <div class="detail-label">${f.label}</div>
        <div class="detail-value">${escapeHtml(f.value || 'N/A')}</div>
    `).join('');
}

const EXTENSION_STATUS = {
    ENABLED: 'Enabled',
    AVAILABLE: 'Available, not enabled',
    NOT_INSTALLED: 'Not installed'
};

// Added below the About fields, so that a failure here leaves those on the page.
function renderDatabaseInfo(database) {
    const fields = [
        { label: 'PostgreSQL', value: database.version },
        ...database.extensions.map(e => ({
            label: `Extension ${e.name}`,
            value: `${EXTENSION_STATUS[e.status] || e.status}${e.status === 'ENABLED' ? ` (${e.version})` : ''}`
                + ` – ${e.purpose}${e.required ? ', required' : ', optional'}`
        }))
    ];
    $('aboutContent').insertAdjacentHTML('beforeend', fields.map(f => `
        <div class="detail-label">${escapeHtml(f.label)}</div>
        <div class="detail-value">${escapeHtml(f.value)}</div>
    `).join('') + `
        <div class="detail-label">Maintenance</div>
        <div class="detail-value">
            <div id="maintenanceStatus" role="status"></div>
            <button id="maintenanceBtn" class="btn btn-primary btn-sm" style="margin: 0.5rem 0;">Optimize database</button>
            <div style="color: var(--text-secondary); font-size: 0.875rem;">
                Runs VACUUM ANALYZE. Can speed up searches that became slow after a scan. Runs by itself every 6 hours.
            </div>
        </div>
    `);
    $('maintenanceBtn').addEventListener('click', optimizeDatabase);
    renderMaintenance(database.maintenance);
}

const MAINTENANCE_POLL_MS = 2000;

function renderMaintenance({ status, dateStarted, durationSeconds, error }) {
    const running = status === 'RUNNING';
    const started = formatDate(dateStarted);
    $('maintenanceStatus').style.color = status === 'FAILED' ? 'red' : '';
    $('maintenanceStatus').textContent = {
        NOT_RUN: 'Not run since the server started',
        RUNNING: `Running since ${started}`,
        FINISHED: `Last run ${started}, took ${formatSeconds(durationSeconds)}`,
        FAILED: `Failed ${started}: ${error || "see the server's log"}`
    }[status] || status;
    $('maintenanceBtn').disabled = running;
    $('maintenanceBtn').textContent = running ? 'Optimizing…' : 'Optimize database';
    if (running) {
        setTimeout(watchMaintenance, MAINTENANCE_POLL_MS);
    }
}

function formatSeconds(seconds) {
    if (seconds < 1) return 'less than a second';
    const s = Math.round(seconds);
    return s < 60 ? `${s} s` : `${Math.floor(s / 60)} min ${s % 60} s`;
}

async function watchMaintenance() {
    try {
        renderMaintenance(await getDatabaseMaintenance());
    } catch (error) {
        // One lost request must not end the watch
        console.error('Failed to load the maintenance status:', error);
        setTimeout(watchMaintenance, MAINTENANCE_POLL_MS);
    }
}

async function optimizeDatabase() {
    $('maintenanceBtn').disabled = true;
    try {
        renderMaintenance(await runDatabaseMaintenance());
    } catch (error) {
        $('maintenanceBtn').disabled = false;
        $('maintenanceStatus').style.color = 'red';
        $('maintenanceStatus').textContent = error.message || 'Failed to start';
    }
}

function renderSettingsTable(settings) {
    $('settingsLoading').style.display = 'none';
    $('settingsTableContainer').style.display = 'block';
    const tbody = $('settingsTable').querySelector('tbody');
    tbody.innerHTML = '';

    if (!settings || settings.length === 0) {
        tbody.innerHTML = '<tr><td colspan="3" style="text-align:center;">No settings found</td></tr>';
        return;
    }

    for (const setting of settings) {
        renderSettingRow(tbody, setting);
    }
}

function renderAiSettings(settings) {
    $('aiSettingsLoading').style.display = 'none';
    $('aiSettingsContainer').style.display = 'block';

    // Get current provider
    const currentProvider = settings.find(s => s.settingName === 'AiProvider');
    const providerValue = currentProvider ? currentProvider.value : 'NONE';

    // Set provider dropdown
    $('aiProviderSelect').value = providerValue;
    currentAiProvider = providerValue;

    // Render Ollama settings
    const ollamaSettings = ['OllamaApiUrl', 'OllamaModelName', 'OllamaApiCode'].map(settingName => {
        const existing = settings.find(s => s.settingName === settingName);
        return existing || { settingName, value: '' };
    });
    const ollamaBody = $('ollamaSettingsTable');
    ollamaBody.innerHTML = '';
    for (const setting of ollamaSettings) {
        renderSettingRow(ollamaBody, setting, setting.settingName === 'OllamaApiCode', saveAiSetting,
            AI_LABELS[setting.settingName]);
    }
    renderEmbeddingRows(ollamaBody, 'OLLAMA', 'Ollama', settings);

    // Render OpenAI settings
    const openaiSettings = ['OpenAiApiKey', 'OpenAiModelName', 'OpenAiBaseUrl'].map(settingName => {
        const existing = settings.find(s => s.settingName === settingName);
        return existing || { settingName, value: '' };
    });
    const openaiBody = $('openaiSettingsTable');
    openaiBody.innerHTML = '';
    for (const setting of openaiSettings) {
        renderSettingRow(openaiBody, setting, setting.settingName === 'OpenAiApiKey', saveAiSetting,
            AI_LABELS[setting.settingName]);
    }
    renderEmbeddingRows(openaiBody, 'OPENAI', 'OpenAi', settings);

    // Render Anthropic settings
    const anthropicSettings = ['AnthropicApiKey', 'AnthropicModelName', 'AnthropicBaseUrl'].map(settingName => {
        const existing = settings.find(s => s.settingName === settingName);
        return existing || { settingName, value: '' };
    });
    const anthropicBody = $('anthropicSettingsTable');
    anthropicBody.innerHTML = '';
    for (const setting of anthropicSettings) {
        renderSettingRow(anthropicBody, setting, setting.settingName === 'AnthropicApiKey', saveAiSetting,
            AI_LABELS[setting.settingName]);
    }

    // Show appropriate provider settings
    updateVisibleProviderSettings(providerValue);
}

function updateVisibleProviderSettings(provider) {
    // Hide all provider settings
    document.querySelectorAll('.provider-settings').forEach(el => el.style.display = 'none');

    // Show selected provider settings
    if (provider === 'OLLAMA') {
        $('ollamaSettings').style.display = 'block';
    } else if (provider === 'OPENAI') {
        $('openaiSettings').style.display = 'block';
    } else if (provider === 'ANTHROPIC') {
        $('anthropicSettings').style.display = 'block';
    }
}

// ================= Embedding model of the AI provider =================

const AI_LABELS = {
    OllamaApiUrl: 'Address',
    OllamaModelName: 'Chat model',
    OllamaApiCode: 'API code',
    OpenAiApiKey: 'API key',
    OpenAiModelName: 'Chat model',
    OpenAiBaseUrl: 'Address (empty for OpenAI itself)',
    AnthropicApiKey: 'API key',
    AnthropicModelName: 'Chat model',
    AnthropicBaseUrl: 'Address (empty for Anthropic itself)'
};

/** What is stored, for going back when a change is cancelled. */
let currentAiProvider = 'NONE';

/** Thrown when the user cancels, so that the row's Save button doesn't say "Saved!". */
class CancelledError extends Error {}

/**
 * Change the provider or its embedding model, asking first if documents have to be processed again.
 * @returns the result, or null if the user cancelled
 */
async function changeModelWithConfirmation(provider, change) {
    let result = await changeEmbeddingModel(provider, change);
    if (!result.applied) {
        if (!await showConfirm(describeModelChange(result))) {
            return null;
        }
        result = await changeEmbeddingModel(provider, { ...change, confirmed: true });
    }
    await loadSemanticSearch();
    return result;
}

function describeModelChange({ documents, modelName, textSentTo, storage }) {
    const model = modelName ? `the embedding model ${modelName}` : 'the built-in embedding model';
    const count = `${documents.toLocaleString()} document${documents === 1 ? '' : 's'}`;
    const lines = [`Semantic search will use ${model}.`];
    if (documents > 0) {
        lines.push(`${count} will be processed again. Until that is done, semantic search doesn't find all of them.`);
    }
    if (storage) {
        lines.push(describeStorage(storage));
    }
    if (storage && !storage.fitsInRow) {
        lines.push("Warning: this model's vectors are too large for fast searches of a large collection. "
            + 'Results are correct, but searches can take many times longer. Models with 1,024 values or fewer suit large collections best.');
    }
    if (textSentTo) {
        lines.push(`The text of every document in the data sources with Embeddings, and every semantic search query, will be sent to ${textSentTo}.`);
    }
    lines.push('Continue?');
    return lines.join('\n\n');
}

/** What the model's vector size means. For information; nothing here can be set. */
function describeStorage({ dimensions, bytesPerMillionChunks, bytesForStoredChunks, searchCost }) {
    let text = `The model turns each chunk of text into ${dimensions.toLocaleString()} values, `
        + `which takes about ${approximateSize(bytesPerMillionChunks)} of database space per million chunks`;
    text += bytesForStoredChunks ? `, or roughly ${approximateSize(bytesForStoredChunks)} for the documents processed so far.` : '.';
    if (searchCost >= 1.25) {
        text += ` Searches read about ${Number(searchCost.toFixed(1)).toLocaleString()} times as much data as with a model of 1,024 values, so a large collection is slower to search.`;
    }
    return text;
}

function approximateSize(bytes) {
    if (bytes < 1e6) return 'less than 1 MB';
    if (bytes < 1e9) return `${Math.round(bytes / 1e6)} MB`;
    const gigabytes = bytes / 1e9;
    return `${gigabytes < 10 ? Number(gigabytes.toFixed(1)).toLocaleString() : Math.round(gigabytes).toLocaleString()} GB`;
}

/** @returns {Promise<boolean>} - false if the user cancelled */
async function chooseProvider(provider) {
    try {
        return await changeModelWithConfirmation(provider, {}) !== null;
    } catch (error) {
        const rows = embeddingRows[provider];
        if (!rows?.model.value) throw error;
        // Its fields are only shown once it is chosen, so there has to be a way to choose it.
        const withoutModel = await showConfirm(
            `${error.message}\n\nChoose this provider anyway, without its embedding model? You can enter it again afterwards.`);
        if (!withoutModel) return false;
        const result = await changeModelWithConfirmation(provider, { modelName: '' });
        if (result) rows.show(result);
        return result !== null;
    }
}

/** Saves an ordinary AI setting. The address and key matter for embeddings too. */
async function saveAiSetting(settingName, value) {
    const isOpenAiAddress = settingName === 'OpenAiBaseUrl';
    if (isOpenAiAddress && currentAiProvider === 'OPENAI' && embeddingRows.OPENAI.model.value) {
        const where = value.trim() || 'api.openai.com';
        if (!await showConfirm(`The text of every document in the data sources with Embeddings, and every semantic search query, will be sent to ${where}.\n\nContinue?`)) {
            throw new CancelledError();
        }
    }
    await setAiSetting(settingName, value);
    await loadSemanticSearch();
}

/** The two embedding rows of each provider, by provider. */
const embeddingRows = {};

/** Embedding model, and once there is one, its query prefix. */
function renderEmbeddingRows(tbody, provider, prefix, settings) {
    const stored = name => settings.find(s => s.settingName === prefix + name)?.value || '';

    renderSettingRow(tbody, { settingName: prefix + 'EmbeddingModelName', value: stored('EmbeddingModelName') }, false,
        async (_, value) => {
            const result = await changeModelWithConfirmation(provider, { modelName: value });
            if (!result) throw new CancelledError();
            rows.show(result);
        }, 'Embedding model (clear to use the built-in model)', 'using the built-in model');
    renderSettingRow(tbody, { settingName: prefix + 'EmbeddingQueryPrefix', value: stored('EmbeddingQueryPrefix') }, false,
        async (_, value) => { await changeModelWithConfirmation(provider, { queryPrefix: value }); },
        'Query prefix', 'none', true);

    const field = name => tbody.querySelector(`[data-setting="${prefix}${name}"]`);
    const rows = {
        model: field('EmbeddingModelName'),
        prefix: field('EmbeddingQueryPrefix'),
        show({ modelName, queryPrefix }) {
            rows.model.value = modelName || '';
            rows.prefix.value = queryPrefix || '';
            rows.prefix.closest('tr').style.display = modelName ? '' : 'none';
        }
    };
    rows.show({ modelName: stored('EmbeddingModelName'), queryPrefix: stored('EmbeddingQueryPrefix') });
    embeddingRows[provider] = rows;
}

function describeAiTest(name, { status, working, detail }, withoutIt) {
    if (working) return `<span style="color: green;">✓ ${name} works</span>`;
    if (working === false) return `<span style="color: red;">✗ ${name}: ${escapeHtml(detail || 'failed')}</span>`;
    if (status === 'MISSING_CONNECTION') {
        return `<span style="color: red;">✗ ${name}: the address or API key is missing</span>`;
    }
    const why = { NO_PROVIDER: 'no provider', NOT_SUPPORTED: 'not offered by this provider', NO_MODEL: 'none entered' }[status];
    return `<span style="color: var(--text-secondary);">– ${name}: ${why || status}, so ${withoutIt}</span>`;
}

// ================= Semantic search card =================

// What each status is called, what to do next, and which button does it. "enable" also retries.
const SEMANTIC_STATUS = {
    EXTENSION_NOT_INSTALLED: {
        label: 'Extension not installed',
        next: 'Install pgvector for your PostgreSQL, then check again.',
        button: 'check'
    },
    NOT_ENABLED: {
        label: 'Not enabled',
        next: 'Enabling it also downloads the built-in embedding model, about 430 MB, if this computer can run it. To use a model from your AI provider instead, enter it under AI first; then nothing is downloaded.',
        button: 'enable'
    },
    ADMINISTRATOR_NEEDED: {
        label: 'Administrator needed',
        next: 'Once that is done, check again.',
        button: 'check'
    },
    BUILT_IN_MODEL_UNSUPPORTED: {
        label: 'Built-in model not supported',
        next: "This computer can't run the built-in embedding model. Enter an embedding model from an AI provider under AI.",
        button: 'check'
    },
    DOWNLOADING_MODEL: {
        label: 'Downloading model',
        next: 'The built-in embedding model, about 430 MB, is being downloaded. You can leave this page.'
    },
    MODEL_DOWNLOAD_FAILED: {
        label: 'Model download failed',
        next: 'Fix the cause, then retry.',
        button: 'enable',
        buttonLabel: 'Retry'
    },
    PROVIDER_UNAVAILABLE: {
        label: 'Provider unavailable',
        next: 'Fix the cause, then retry.',
        button: 'check',
        buttonLabel: 'Retry'
    },
    READY: { label: 'Ready' }
};

const SEMANTIC_POLL_MS = 2000;
let semanticPoll = null;

function renderSemanticSearch({ status, detail }) {
    $('semanticLoading').style.display = 'none';
    $('semanticContainer').style.display = 'block';

    const known = SEMANTIC_STATUS[status] || { label: status, button: 'check' };
    $('semanticStatus').textContent = known.label;
    $('semanticStatus').style.color = status === 'READY' ? 'green' : '';
    $('semanticDetail').textContent = detail || '';
    $('semanticDetail').style.display = detail ? 'block' : 'none';
    $('semanticNext').textContent = known.next || '';
    $('semanticNext').style.display = known.next ? 'block' : 'none';

    $('semanticEnableBtn').style.display = known.button === 'enable' ? '' : 'none';
    $('semanticEnableBtn').textContent = known.buttonLabel || 'Enable';
    $('semanticCheckBtn').style.display = known.button === 'check' ? '' : 'none';
    $('semanticCheckBtn').textContent = known.buttonLabel || 'Check again';

    clearTimeout(semanticPoll);
    if (status === 'DOWNLOADING_MODEL') {
        semanticPoll = setTimeout(loadSemanticSearch, SEMANTIC_POLL_MS);
    }
}

/** The embedding model in the stored settings, and where it runs. */
function describeEmbeddingModel(aiSettings) {
    const stored = name => (aiSettings.find(s => s.settingName === name)?.value || '').trim();
    const [providerName, prefix, address] = {
        OLLAMA: ['Ollama', 'Ollama', stored('OllamaApiUrl')],
        OPENAI: ['OpenAI', 'OpenAi', stored('OpenAiBaseUrl') || 'https://api.openai.com']
    }[stored('AiProvider')] || [];
    const model = prefix && stored(prefix + 'EmbeddingModelName');
    if (!model) return 'Built-in';
    // Only the host: an address can hold a password
    const host = URL.canParse(address) ? new URL(address).host : '';
    return `${model} (${providerName}${host ? ' at ' + host : ''})`;
}

async function loadSemanticModel() {
    try {
        $('semanticModel').textContent = describeEmbeddingModel(await getAiSettings());
        $('semanticModelRow').style.display = '';
    } catch (error) {
        console.error('Failed to load the embedding model:', error);
        $('semanticModelRow').style.display = 'none';
    }
}

async function loadSemanticSearch() {
    try {
        const [status] = await Promise.all([getSemanticSearchStatus(), loadSemanticModel()]);
        renderSemanticSearch(status);
        $('semanticResult').textContent = '';
    } catch (error) {
        console.error('Failed to load semantic search status:', error);
        $('semanticLoading').style.display = 'none';
        $('semanticContainer').style.display = 'block';
        $('semanticResult').innerHTML =
            `<span style="color:red;">✗ ${escapeHtml(error.message || 'Failed to load the status')}</span>`;
        // One lost request must not end the watch over a download
        if (semanticPoll !== null) {
            semanticPoll = setTimeout(loadSemanticSearch, SEMANTIC_POLL_MS);
        }
    }
}

function wireSemanticSearchCard() {
    const wire = (button, busyLabel, action) => button.addEventListener('click', async () => {
        const label = button.textContent;
        button.disabled = true;
        button.textContent = busyLabel;
        $('semanticResult').textContent = '';
        try {
            renderSemanticSearch(await action());
        } catch (error) {
            button.textContent = label;
            $('semanticResult').innerHTML =
                `<span style="color:red;">✗ ${escapeHtml(error.message || 'Failed')}</span>`;
        } finally {
            button.disabled = false;
        }
    });
    wire($('semanticEnableBtn'), 'Enabling…', enableSemanticSearch);
    wire($('semanticCheckBtn'), 'Checking…', checkSemanticSearch);
}

// ================= Face recognition model card =================

// Reveal the affirmation (built-in) or URL field (custom) for the chosen mode. Purely presentational.
function updateVisibleFaceModelSettings(mode) {
    $('faceModelBuiltin').style.display = mode === 'BUILTIN' ? 'block' : 'none';
    $('faceModelCustom').style.display = mode === 'CUSTOM' ? 'block' : 'none';
}

// Reflect a status the server returned. Everything the card shows comes from here rather than from
// the form, so a rejected or adjusted value can never be left displayed as though it took.
function renderFaceModelStatus(status) {
    $('faceModelSelect').value = status.mode;
    $('faceModelUrl').value = status.url || '';
    $('faceModelAck').checked = false; // affirmation is per-selection, never remembered
    const count = status.enabledDatasourceCount;
    $('faceModelEnabledCount').textContent = count > 0
        ? `${count} datasource${count === 1 ? '' : 's'} use face recognition — changing the model re-groups all of them`
        : '';

    // The threshold only means something once a model defines the cosine scale it is measured on.
    $('faceThresholdRow').style.display = status.mode === 'NONE' ? 'none' : 'block';
    $('faceThresholdInput').value = status.threshold;
    const derived = status.derivedThreshold;
    $('faceThresholdDerived').innerHTML = Math.abs(derived - status.threshold) < 1e-9
        ? `This model's own measurements imply <strong>${derived}</strong>, which is what is in force.`
        : `This model's own measurements imply <strong>${derived}</strong>. `
          + `<a href="#" id="faceThresholdReset">Reset to it</a>.`;
    const resetLink = $('faceThresholdReset');
    if (resetLink) {
        resetLink.addEventListener('click', (e) => {
            e.preventDefault();
            $('faceThresholdInput').value = derived;
        });
    }

    updateVisibleFaceModelSettings(status.mode);
}

// Read current state from the server and reflect it in the card. Also the reload-after-error path:
// on a rejected set we re-read so the card never shows a mode the instance did not accept.
async function loadFaceModel() {
    const status = await getFaceEmbeddingModel();
    $('faceModelLoading').style.display = 'none';
    $('faceModelContainer').style.display = 'block';
    renderFaceModelStatus(status);
}

function wireFaceModelCard() {
    $('faceModelSelect').addEventListener('change', (e) => {
        updateVisibleFaceModelSettings(e.target.value);
        $('faceModelResult').textContent = '';
    });

    $('faceThresholdSaveBtn').addEventListener('click', async () => {
        const btn = $('faceThresholdSaveBtn');
        const resultSpan = $('faceThresholdResult');
        const threshold = parseFloat($('faceThresholdInput').value);
        if (!Number.isFinite(threshold)) {
            resultSpan.innerHTML = '<span style="color:red;">✗ Enter a number</span>';
            return;
        }

        const count = parseInt($('faceModelEnabledCount').textContent, 10) || 0;
        const confirmed = await showConfirm(
            `Re-group every face at threshold ${threshold}?`
            + (count > 0 ? ` This rebuilds the groups across ${count} datasource${count === 1 ? '' : 's'}.` : '')
            + ' Names you have assigned are carried over where the new grouping still supports them.');
        if (!confirmed) {
            return;
        }

        btn.disabled = true;
        resultSpan.innerHTML = '<span style="color:#999;">Re-grouping…</span>';
        try {
            renderFaceModelStatus(await setFaceGroupingThreshold(threshold));
            resultSpan.innerHTML = '<span style="color:green;">✓ Re-grouped</span>';
        } catch (error) {
            // Rejected (out of range, or a drain in flight): nothing changed, so show why and put
            // the value in force back in the field.
            resultSpan.innerHTML = `<span style="color:red;">✗ ${escapeHtml(error.message || 'Failed')}</span>`;
            try { await loadFaceModel(); } catch (e) { /* leave the error visible */ }
        } finally {
            btn.disabled = false;
        }
    });

    $('faceModelSaveBtn').addEventListener('click', async () => {
        const btn = $('faceModelSaveBtn');
        const resultSpan = $('faceModelResult');
        const mode = $('faceModelSelect').value;
        const url = $('faceModelUrl').value.trim();
        const ack = $('faceModelAck').checked;

        btn.disabled = true;
        resultSpan.innerHTML = '<span style="color:#999;">Saving…</span>';
        try {
            const status = await setFaceEmbeddingModel(mode, mode === 'CUSTOM' ? url : null, ack);
            resultSpan.innerHTML = '<span style="color:green;">✓ Saved</span>';
            // Authoritative state, not the form: a new model brings its own derived threshold.
            renderFaceModelStatus(status);
        } catch (error) {
            // Nothing was applied; the previous selection stands. Re-read so the card cannot show a
            // mode the instance did not accept, and surface the probe's numbers from the message.
            resultSpan.innerHTML = `<span style="color:red;">✗ ${escapeHtml(error.message || 'Failed')}</span>`;
            try { await loadFaceModel(); } catch (e) { /* leave the error visible */ }
        } finally {
            btn.disabled = false;
        }
    });
}

function renderSettingRow(tbody, setting, isPassword = false, saveSetting = setUserSetting,
        label = setting.settingName, hint = '', isMultiline = false) {
    const tr = document.createElement('tr');
    // Detect if value is numeric (integer or float)
    const isNumeric = /^-?\d+(\.\d+)?$/.test(setting.value);
    const inputType = isPassword ? 'password' : (isNumeric ? 'number' : 'text');
    const displayValue = setting.value || '';
    // Sensitive keys come back redacted (empty) from the server, so the box is always blank.
    // Signal that a value may already be stored and that submitting leaves it untouched.
    const placeholder = isPassword ? '**** enter to replace' : hint;
    const attributes = `placeholder="${escapeHtml(placeholder)}" data-setting="${escapeHtml(setting.settingName)}" aria-label="${escapeHtml(label)}"`;

    tr.innerHTML = `
        <td class="setting-name">${escapeHtml(label)}</td>
        <td class="setting-value">
            ${isMultiline
                // An input would drop line breaks, and some query prefixes have one. The first line break
                // after the tag isn't part of the value.
                ? `<textarea rows="2" ${attributes}>\n${escapeHtml(displayValue)}</textarea>`
                : `<input type="${inputType}" value="${escapeHtml(displayValue)}" ${attributes} />`}
        </td>
        <td class="setting-action">
            <button class="btn btn-primary btn-save" data-setting="${escapeHtml(setting.settingName)}">Save</button>
        </td>
    `;
    tbody.appendChild(tr);

    // Add event listener for save button
    const btn = tr.querySelector('.btn-save');
    btn.addEventListener('click', async (e) => {
        const settingName = btn.dataset.setting;
        const input = tr.querySelector('input, textarea');
        const newValue = input.value;
        // A blank sensitive field means "leave the stored key as-is" — never overwrite it with "".
        if (isPassword && newValue === '') {
            btn.textContent = 'Unchanged';
            setTimeout(() => { btn.textContent = 'Save'; }, 1000);
            return;
        }
        btn.disabled = true;
        btn.textContent = 'Saving...';
        try {
            await saveSetting(settingName, newValue);
            btn.textContent = 'Saved!';
            setTimeout(() => { btn.textContent = 'Save'; btn.disabled = false; }, 1000);
        } catch (err) {
            btn.disabled = false;
            if (err instanceof CancelledError) {
                btn.textContent = 'Save';
                return;
            }
            btn.textContent = 'Error';
            await showAlert('Failed to update setting: ' + (err?.message || err));
        }
    });
}
