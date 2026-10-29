import json


def configure(root, **overrides):
    values = {
        'namespace': 'com.zoffl.mybot',
        'uiPackage': 'com.zoffl.mybot.ui',
        'appStateType': 'com.zoffl.mybot.ui.AppState',
        'appStateService': 'com.zoffl.mybot.ui.AppStateService',
        'resultType': 'com.zoffl.mybot.result.Result',
        'atomicWriter': 'com.zoffl.mybot.storage.writeAtomically',
        'componentFactory': 'com.zoffl.mybot.di.AndroidComponentFactory',
    }
    values.update(overrides)
    (root / 'android-app-strategy.json').write_text(json.dumps(values), encoding='utf-8')
