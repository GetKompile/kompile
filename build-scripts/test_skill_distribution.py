"""Optional skill overlay packaging checks; no native build or real installation needed.

Run: python3 build-scripts/test_skill_distribution.py
"""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class SkillDistributionTest(unittest.TestCase):
    def _create_fixture_skills(self, base: Path) -> Path:
        skills = base / "skills" / "sample-skill"
        refs = skills / "references"
        refs.mkdir(parents=True)
        (skills / "SKILL.md").write_text("# sample-skill\n", encoding="utf-8")
        (refs / "guide.md").write_text("reference\n", encoding="utf-8")
        return base / "skills"

    def assert_package(self, source: Path, install: Path):
        files = [p for p in source.rglob("*") if p.is_file()]
        self.assertTrue(any(p.name == "SKILL.md" for p in files))
        self.assertTrue(any("references" in p.parts for p in files))
        for path in files:
            target = install / "lib/skills" / path.relative_to(source)
            self.assertEqual(path.read_bytes(), target.read_bytes(), str(target))

    def test_shell_staging_copies_optional_skill_packages_when_present(self):
        script = (ROOT / "build-dist.sh").read_text()
        start = script.index("# Optional skill packages")
        end = script.index("# The agent CLI is part of the full CLI contract", start)
        with tempfile.TemporaryDirectory() as tmp:
            workspace = Path(tmp) / "repo"
            workspace.mkdir()
            source = self._create_fixture_skills(workspace)
            install = Path(tmp) / "dist with spaces"
            env = dict(os.environ, DIST_DIR=str(install))
            subprocess.run(["bash", "-eu", "-c", script[start:end]],
                           cwd=workspace, env=env, check=True, capture_output=True, timeout=30)
            self.assert_package(source, install)

    def test_shell_staging_succeeds_without_skills_directory(self):
        script = (ROOT / "build-dist.sh").read_text()
        start = script.index("# Optional skill packages")
        end = script.index("# The agent CLI is part of the full CLI contract", start)
        with tempfile.TemporaryDirectory() as tmp:
            workspace = Path(tmp) / "repo"
            workspace.mkdir()
            install = Path(tmp) / "dist"
            env = dict(os.environ, DIST_DIR=str(install))
            subprocess.run(["bash", "-eu", "-c", script[start:end]],
                           cwd=workspace, env=env, check=True, capture_output=True, timeout=30)
            self.assertFalse((install / "lib/skills").exists())

    def test_developer_install_keeps_user_skills(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            checkout = root / "checkout"
            checkout.mkdir()
            shutil.copy2(ROOT / "install.sh", checkout / "install.sh")
            source = self._create_fixture_skills(checkout)
            home = root / "home"
            home.mkdir()
            install = home / ".kompile"
            override = install / "skills/sample-skill.md"
            override.parent.mkdir(parents=True)
            override.write_text("User-owned override")
            env = dict(os.environ, HOME=str(home), KOMPILE_INSTALL_DIR=str(install))
            subprocess.run(["bash", str(checkout / "install.sh"), "--dev"],
                           cwd=checkout, env=env, check=True, capture_output=True, timeout=30)
            self.assert_package(source, install)
            self.assertEqual("User-owned override", override.read_text())


if __name__ == "__main__":
    unittest.main()
