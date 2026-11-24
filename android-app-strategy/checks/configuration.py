import json


def load(root, *keys, module=None):
    path = root / 'android-app-strategy.json'
    values = json.loads(path.read_text(encoding='utf-8'))
    values.update(values.get('modules', {}).get(module, {}))
    for key in keys:
        if not isinstance(values.get(key), str) or not values[key]:
            raise ValueError(f'{path}: Configure {key} with a fully qualified Kotlin name.')
    return values
