def prepare_selection(source):
    interactive = source / "packages/coding-agent/src/modes/interactive"

    def read(name):
        return (interactive / name).read_text()

    def body(text, start, end):
        if text.count(start) != 1 or text.count(end) != 1:
            raise ValueError("Pinned Pi selection integration changed")
        return text.split(start, 1)[1].split(end, 1)[0]

    def clean(text):
        return "\n".join(line for line in text.splitlines() if not line.lstrip().startswith("//"))

    models = read("components/model-selector.ts")
    default_start = "\tprivate isDefaultModel(model: Model<any>): boolean {\n"
    default_end = "\n\tprivate isDefaultSearch(query: string): boolean {"
    default_body = body(models, default_start, default_end)
    default_function = clean(default_body.rsplit("\n\t}", 1)[0]).replace("this.defaultModel", "defaultModel")
    search_start = "\tprivate isDefaultSearch(query: string): boolean {\n"
    search_end = "\n\tprivate setScope(scope: ModelScope): void {"
    search_body = body(models, search_start, search_end)
    search_function = clean(search_body.rsplit("\n\t}", 1)[0])
    sort_start = "\tprivate sortModels(models: ModelItem[]): ModelItem[] {\n"
    sort_end = "\n\tprivate getScopeText(): string {"
    sort = body(models, sort_start, sort_end).rsplit("\n\t}", 1)[0]
    sort = clean(sort).replace("this.currentModel", "currentModel").replace("this.isDefaultModel(", "isDefaultModel(")
    filter_start = "\tprivate filterModels(query: string): void {\n"
    filter_end = "\n\tprivate updateList(): void {"
    filtering = body(models, filter_start, filter_end).split("\n\t\tthis.selectedIndex =", 1)[0]
    filtering = clean(filtering).replace("this.activeModels", "activeModels").replace("this.filteredModels", "filteredModels").replace("this.isDefaultModel(", "isDefaultModel(").replace("this.isDefaultSearch(query)", "isDefaultModelSearch(query)")
    helper = '\nfunction matchesDefaultModel(model: Model<any>, defaultModel: DefaultModelReference | undefined): boolean {\n' + default_function + '\n}\nfunction isDefaultModelSearch(query: string): boolean {\n' + search_function + '\n}\n'
    helper += '\nexport function selectModelRows(models: Model<any>[], currentModel: Model<any> | undefined, defaultModel: DefaultModelReference | undefined, query: string, scoped = false): ModelItem[] {\n\tconst isDefaultModel = (model: Model<any>) => matchesDefaultModel(model, defaultModel);\n\tconst items = models.map(model => ({provider: model.provider, id: model.id, model}));\n\tconst activeModels = scoped ? items : (() => {\n' + sort.replace("[...models]", "[...items]") + '\n\t})();\n\tlet filteredModels: ModelItem[];\n' + filtering + '\n\treturn filteredModels;\n}\n'
    sort_replacement = '\t\treturn selectModelRows(models.map(item => item.model), this.currentModel, this.defaultModel, "");\n\t}\n'
    original_sort = body(models, sort_start, sort_end)
    models = models.replace(sort_start + original_sort, sort_start + sort_replacement)
    original_filter = body(models, filter_start, filter_end)
    filter_replacement = '\t\tthis.filteredModels = selectModelRows(this.activeModels.map(item => item.model), this.currentModel, this.defaultModel, query, true);\n\t\tthis.selectedIndex = query ? 0 : Math.min(this.selectedIndex, Math.max(0, this.filteredModels.length - 1));\n\t\tthis.updateList();\n\t}\n'
    models = models.replace(filter_start + original_filter, filter_start + filter_replacement)
    models = models.replace(default_start + default_body, default_start + '\t\treturn matchesDefaultModel(model, this.defaultModel);\n\t}\n')
    models = models.replace(search_start + search_body, "")
    (interactive / "components/model-selector.ts").write_text(models + helper)

    oauth = read("components/oauth-selector.ts")
    start = "\tprivate filterProviders(query: string): void {\n"
    end = "\n\tprivate updateList(): void {"
    original = body(oauth, start, end)
    expression = original.split("this.filteredProviders = ", 1)[1].split(";\n", 1)[0].replace("this.allProviders", "providers")
    oauth = oauth.replace(start + original, start + '\t\tthis.filteredProviders = selectProviderRows(this.allProviders, query);\n\t\tthis.selectedIndex = Math.max(0, Math.min(this.selectedIndex, Math.max(0, this.filteredProviders.length - 1)));\n\t\tthis.updateList();\n\t}\n')
    oauth += '\nexport function selectProviderRows(providers: AuthSelectorProvider[], query: string): AuthSelectorProvider[] {\n\treturn ' + expression + ';\n}\n'
    (interactive / "components/oauth-selector.ts").write_text(oauth)

    mode = read("interactive-mode.ts")
    start = '\tprivate getLoginProviderOptions(authType?: "oauth" | "api_key"): AuthSelectorProvider[] {\n'
    end = '\n\tprivate async getLogoutProviderOptions()'
    original = body(mode, start, end)
    options = clean(original.rsplit("\n\t}", 1)[0]).replace("this.session.modelRuntime", "modelRuntime")
    mode = mode.replace(start + original, start + '\t\treturn getLoginProviderOptions(this.session.modelRuntime, authType);\n\t}\n')
    module = 'import type { ModelRuntime } from "../../core/model-runtime.ts";\nimport type { AuthSelectorProvider } from "./components/oauth-selector.ts";\n'
    module += 'export function getLoginProviderOptions(modelRuntime: ModelRuntime, authType?: "oauth" | "api_key"): AuthSelectorProvider[] {\n' + options + '\n}\n'
    mode = 'import { getLoginProviderOptions } from "./provider-selection.ts";\n' + mode
    (interactive / "interactive-mode.ts").write_text(mode)
    (interactive / "provider-selection.ts").write_text(module)

    core = source / "packages/coding-agent/src/core"
    durable = source / "packages/coding-agent/src/experimental/durable"
    session = (core / "agent-session.ts").read_text()
    start = "\tprivate _addPersistedDefaultToNonEmptyScope(model: Model<any>): void {\n"
    end = "\n\t/**\n\t * Cycle to next/previous model."
    original = body(session, start, end)
    scope = original.rsplit("\n\t}", 1)[0].replace("this._scopedModels", "scopedModels").replace("this.settingsManager", "settings").replace("return;", "return scopedModels;")
    session = session.replace(start + original, start + "\t\tthis._scopedModels = addPersistedDefaultToNonEmptyScope(this.settingsManager, this._scopedModels, model);\n\t}\n")
    auth = '\t\tif (!(await this._modelRuntime.checkAuth(model.provider))) {\n\t\t\tthrow new Error(`No API key for ${model.provider}/${model.id}`);\n\t\t}'
    if session.count(auth) != 1:
        raise ValueError("Pinned Pi model authentication integration changed")
    session = session.replace(auth, "\t\tawait requireModelAuth(this._modelRuntime, model);")
    session = 'import { addPersistedDefaultToNonEmptyScope, requireModelAuth } from "./model-selection.ts";\n' + session
    (core / "agent-session.ts").write_text(session)
    runtime = (durable / "runtime.ts").read_text()
    resolution = '\t\t\t\t\tconst model = modelRuntime.getModel(ref.provider, ref.modelId);\n\t\t\t\t\tif (model === undefined) throw new Error(`Unknown model: ${ref.provider}/${ref.modelId}`);'
    if runtime.count(resolution) != 1:
        raise ValueError("Pinned Pi model reference integration changed")
    runtime = runtime.replace(resolution, "\t\t\t\t\tconst model = resolveModelReference(modelRuntime, ref);")
    command = "\t\tconst command = (operation: () => Promise<void>): Promise<void> => {\n\t\t\tqueue = queue.then(operation).catch(fail);\n\t\t\treturn queue;\n\t\t};"
    option = "export interface OpenDurableOptions {\n"
    if runtime.count(command) != 1 or runtime.count(option) != 1:
        raise ValueError("Pinned Pi command result integration changed")
    runtime = runtime.replace(option, option + "\treadonly propagateCommandErrors?: boolean;\n")
    runtime = runtime.replace(command, "\t\tconst command = (operation: () => Promise<void>): Promise<void> => {\n\t\t\tconst result = queue.then(operation);\n\t\t\tqueue = result.catch(fail);\n\t\t\treturn options.propagateCommandErrors ? result : queue;\n\t\t};")
    (durable / "runtime.ts").write_text('import { resolveModelReference } from "../../core/model-selection.ts";\n' + runtime)
    module = 'import type { ThinkingLevel } from "@earendil-works/pi-agent-core";\nimport { type Model, modelsAreEqual } from "@earendil-works/pi-ai/compat";\nimport type { ModelRuntime } from "./model-runtime.ts";\nimport type { SettingsManager } from "./settings-manager.ts";\nimport { resolveModelScopeFromModels } from "./model-resolver.ts";\n'
    module += 'export function addPersistedDefaultToNonEmptyScope(settings: SettingsManager, scopedModels: Array<{ model: Model<any>; thinkingLevel?: ThinkingLevel }>, model: Model<any>) {\n' + scope + '\n\treturn scopedModels;\n}\n'
    module += 'export async function requireModelAuth(runtime: ModelRuntime, model: Model<any>): Promise<void> {\n' + auth.replace("this._modelRuntime", "runtime") + '\n}\n'
    module += 'export function resolveModelReference(modelRuntime: ModelRuntime, ref: {provider: string; modelId: string}) {\n' + resolution + '\n\treturn model;\n}\n'
    module += 'export async function persistDefaultModel(settings: SettingsManager, runtime: ModelRuntime, ref: {provider: string; modelId: string}): Promise<void> {\n\tconst model = resolveModelReference(runtime, ref);\n\tawait requireModelAuth(runtime, model);\n\tconst { scopedModels } = resolveModelScopeFromModels(settings.getEnabledModels() ?? [], runtime.getAvailableSnapshot());\n\tsettings.setDefaultModelAndProvider(model.provider, model.id);\n\taddPersistedDefaultToNonEmptyScope(settings, scopedModels, model);\n}\n'
    (core / "model-selection.ts").write_text(module)
    tui = (durable / "tui.ts").read_text()
    start = "\t#syncStatus(live: LiveState): void {\n"
    end = "\t\tif (text === this.#statusText) return;"
    original = body(tui, start, end)
    status = original.replace('let text = "";', 'let text = "";\n\t\tlet activity: "idle" | "working" | "compacting" | "retrying" = "idle";')
    status = status.replace('text = `Retrying (attempt', 'activity = "retrying";\n\t\t\ttext = `Retrying (attempt')
    status = status.replace('} else if (generation?.deferred !== undefined) text = "Waiting for deferred response...";', '} else if (generation?.deferred !== undefined) { activity = "working"; text = "Waiting for deferred response..."; }')
    status = status.replace('else if (compaction !== undefined) {', 'else if (compaction !== undefined) {\n\t\t\tactivity = compaction.retry ? "retrying" : "compacting";')
    status = status.replace('} else if (runningTool !== undefined) text = `Running ${runningTool.name}... (esc to abort)`;', '} else if (runningTool !== undefined) { activity = "working"; text = `Running ${runningTool.name}... (esc to abort)`; }')
    status = status.replace('else if (live.run !== undefined) text = "Working... (esc to abort)";', 'else if (live.run !== undefined) { activity = "working"; text = "Working... (esc to abort)"; }')
    tui = tui.replace(start + original, start + "\t\tconst text = projectWorkingStatus(live).message;\n")
    (durable / "tui.ts").write_text('import { projectWorkingStatus } from "./status.ts";\n' + tui)
    (durable / "status.ts").write_text('import type { LiveState } from "@earendil-works/pi-durable";\nexport function projectWorkingStatus(live: LiveState) {\n' + status + '\n\treturn {activity, message: text};\n}\n')
