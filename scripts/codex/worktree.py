import argparse
import os
import subprocess
import sys
from pathlib import Path


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=("setup", "cleanup"))
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[2]
    listing = subprocess.run(
        ["git", "worktree", "list", "--porcelain", "-z"],
        cwd=root,
        capture_output=True,
        text=True,
        check=True,
    ).stdout
    source = Path(listing.split("\0", 1)[0].removeprefix("worktree "))
    if root.samefile(source):
        raise ValueError("Run this script in a linked worktree")
    dir_paths = (Path("build/dependencies"), Path("tasks"))
    paths = dir_paths + (Path("local.properties"), Path(".env"))
    links = []
    for relative in paths:
        target = root / relative
        original = source / relative
        present = os.path.lexists(target)
        if present:
            if relative in dir_paths:
                linked = (
                    target.is_junction() or target.is_symlink()
                ) and target.resolve() == original.resolve()
            else:
                linked = (
                    not target.is_symlink()
                    and original.exists()
                    and target.samefile(original)
                )
            if not linked:
                raise ValueError(
                    "Refusing to change a path that is not the expected link: "
                    + str(target)
                )
        if args.action == "setup" and not original.exists():
            raise FileNotFoundError(original)
        links.append((target, original, present))
    if args.action == "cleanup":
        for target, original, present in links:
            if present:
                if target.is_junction() or (target.is_symlink() and target.is_dir()):
                    target.rmdir() if target.is_junction() else target.unlink()
                else:
                    target.unlink()
        return
    created = []
    try:
        for target, original, present in links:
            if present:
                continue
            target.parent.mkdir(parents=True, exist_ok=True)
            if original.is_dir():
                if os.name == "nt":
                    subprocess.run(
                        [
                            "powershell.exe",
                            "-NoProfile",
                            "-NonInteractive",
                            "-Command",
                            "$ErrorActionPreference = 'Stop'; $null = New-Item -ItemType Junction -Path $env:MYBOT_LINK_PATH -Target $env:MYBOT_LINK_TARGET",
                        ],
                        env=dict(
                            os.environ,
                            MYBOT_LINK_PATH=str(target),
                            MYBOT_LINK_TARGET=str(original),
                        ),
                        check=True,
                    )
                else:
                    target.symlink_to(original, target_is_directory=True)
            else:
                os.link(original, target)
            created.append(target)
    except Exception:
        for target in reversed(created):
            target.rmdir() if target.is_junction() else target.unlink()
        raise


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        sys.exit(str(error))
