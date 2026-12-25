import json


def configure(root, **overrides):
    values = {
        'namespace': 'com.zoffl.android.bot',
        'uiPackage': 'com.zoffl.android.bot.ui',
        'resultType': 'com.zoffl.android.bot.result.Result',
        'atomicWriter': 'com.zoffl.android.bot.storage.writeAtomically',
        'componentFactory': 'com.zoffl.android.bot.di.AndroidComponentFactory',
    }
    values.update(overrides)
    (root / 'android-tooling.json').write_text(json.dumps(values), encoding='utf-8')
