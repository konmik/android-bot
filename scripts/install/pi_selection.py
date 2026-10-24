import re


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
    mode = mode.replace("\tdefaultModelPerProvider,\n", "")
    start = '\tprivate getLoginProviderOptions(authType?: "oauth" | "api_key"): AuthSelectorProvider[] {\n'
    end = '\n\tprivate async getLogoutProviderOptions()'
    original = body(mode, start, end)
    options = clean(original.rsplit("\n\t}", 1)[0]).replace("this.session.modelRuntime", "modelRuntime")
    mode = mode.replace(start + original, start + '\t\treturn getLoginProviderOptions(this.session.modelRuntime, authType);\n\t}\n')
    unknown = re.search(r"function isUnknownModel\([^\n]+\n.*?\n}", mode, re.S).group(0)
    default = re.search(r"function hasDefaultModelProvider\([^\n]+\n.*?\n}", mode, re.S).group(0)
    guidance = re.search(r"function llamaCppPostLoginGuidance\([^\n]+\n.*?\n}", mode, re.S).group(0)
    decision_start = "\t\t\tlet selectedModel: Model<any> | undefined;"
    decision_end = "\n\n\t\t\tawait this.updateAvailableProviderCount();"
    decision = body(mode, decision_start, decision_end)
    decision = decision_start + decision
    mode = mode.replace(decision, '\t\t\tconst { selectedModel, selectionError } = await selectAuthenticatedModel(this.session.modelRuntime, previousModel, providerId, actionLabel, model => this.session.setModel(model, { persist: true }));')
    defer_start = "\t\tconst deferSelection =\n"
    defer_end = "\n\t\tconst finishAuthentication = async () => {"
    defer_body = body(mode, defer_start, defer_end)
    mode = mode.replace(defer_start + defer_body, '\t\tconst deferSelection = deferAuthenticatedModel(session.modelRuntime, previousModel, providerId);')
    decision = clean(decision).replace("this.session.modelRuntime", "modelRuntime").replace("await this.session.setModel(selectedModel, { persist: true });", "await setModel(selectedModel);")
    module = 'import type { Model } from "@earendil-works/pi-ai";\nimport type { ModelRuntime } from "../../core/model-runtime.ts";\nimport { defaultModelPerProvider } from "../../core/model-resolver.ts";\nimport type { AuthSelectorProvider } from "./components/oauth-selector.ts";\n'
    module += unknown + '\n' + default + '\n' + guidance + '\n'
    module += 'export function getLoginProviderOptions(modelRuntime: ModelRuntime, authType?: "oauth" | "api_key"): AuthSelectorProvider[] {\n' + options + '\n}\n'
    module += 'export function deferAuthenticatedModel(modelRuntime: ModelRuntime, previousModel: Model<any> | undefined, providerId: string): boolean {\n\treturn ' + defer_body.strip().replace("session.modelRuntime", "modelRuntime") + '\n}\n'
    module += 'export async function selectAuthenticatedModel(modelRuntime: ModelRuntime, previousModel: Model<any> | undefined, providerId: string, actionLabel: string, setModel: (model: Model<any>) => Promise<void>): Promise<{selectedModel?: Model<any>; selectionError?: string}> {\n' + decision + '\n\treturn {selectedModel, selectionError};\n}\n'
    for definition in (unknown, default, guidance):
        mode = mode.replace(definition, "")
    mode = 'import { getLoginProviderOptions, deferAuthenticatedModel, selectAuthenticatedModel } from "./provider-selection.ts";\n' + mode
    (interactive / "interactive-mode.ts").write_text(mode)
    (interactive / "provider-selection.ts").write_text(module)
