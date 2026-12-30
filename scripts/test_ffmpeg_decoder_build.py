#!/usr/bin/env python3
"""Runs ffmpeg-decoder/build.sh against a throwaway media checkout. Nothing is downloaded or compiled.

    python3 -m unittest scripts/test_ffmpeg_decoder_build.py
"""

import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).parent / "ffmpeg-decoder/build.sh"
JNI = "libraries/decoder_ffmpeg/src/main/jni"
AAR = "libraries/decoder_ffmpeg/buildout/outputs/aar/lib-decoder-ffmpeg-release.aar"
PATCH = f"""\
--- a/{JNI}/ffmpeg_jni.cc
+++ b/{JNI}/ffmpeg_jni.cc
@@ -1,3 +1,3 @@
 first
-stock
+patched
 last
"""


class DecoderBuildTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="decoder-build-")
        self.addCleanup(temporary.cleanup)
        root = Path(temporary.name).resolve()
        # The real script, in a repository of its own so its output lands there
        self.repo = root / "repo"
        self.script = self.repo / "scripts/ffmpeg-decoder/build.sh"
        self.script.parent.mkdir(parents=True)
        shutil.copy(SCRIPT, self.script)
        (self.script.parent / "channel-changes.patch").write_text(PATCH)
        self.env = {
            "PATH": os.environ["PATH"],
            "HOME": str(root),
            "ANDROID_HOME": str(root / "sdk"),
            "ANDROID_NDK_HOME": str(root / "ndk"),
            "GIT_CONFIG_NOSYSTEM": "1",
            "GIT_CEILING_DIRECTORIES": str(root),
        }

        # Existing checkouts, so the script clones neither. The build steps are stand-ins.
        self.work = root / "work"
        (self.work / "ffmpeg").mkdir(parents=True)
        self.media = self.work / "media"
        self.source = self.media / JNI / "ffmpeg_jni.cc"
        self.source.parent.mkdir(parents=True)
        self.source.write_text("first\nstock\nlast\n")
        self.notes = self.media / "RELEASENOTES.md"
        self.notes.write_text("notes\n")
        (self.media / ".gitignore").write_text("local.properties\nbuildout\nffmpeg\n")
        self.executable(self.media / JNI / "build_ffmpeg.sh", "#!/bin/sh\n# --disable-postproc\n")
        self.executable(
            self.media / "gradlew",
            f"#!/bin/sh\nmkdir -p {os.path.dirname(AAR)}\ncat {JNI}/ffmpeg_jni.cc local.properties > {AAR}\n",
        )
        self.git("init", "-q")
        self.git("add", "-A")
        self.git("-c", "user.name=test", "-c", "user.email=test@example.com", "commit", "-qm", "media")

    @staticmethod
    def executable(path, text):
        path.write_text(text)
        path.chmod(0o755)

    def git(self, *args):
        return subprocess.run(
            ["git", *args], cwd=self.media, env=self.env, check=True, capture_output=True, text=True
        ).stdout

    def build(self):
        return subprocess.run(
            ["bash", str(self.script), str(self.work)], cwd=self.work, env=self.env, capture_output=True, text=True
        )

    def assert_built(self, settings):
        result = self.build()
        self.assertEqual(0, result.returncode, result.stderr)
        built = (self.repo / "app/libs/lib-decoder-ffmpeg-release.aar").read_text()
        self.assertEqual("first\npatched\nlast\n" + settings, built)

    def assert_stops_and_keeps(self, path, text):
        before = self.git("status", "--porcelain"), self.git("diff", "HEAD")
        result = self.build()
        self.assertEqual(text, path.read_text())
        self.assertEqual(before, (self.git("status", "--porcelain"), self.git("diff", "HEAD")))
        self.assertNotEqual(0, result.returncode)
        self.assertIn(str(self.media), result.stderr)
        self.assertFalse((self.repo / "app/libs").exists())

    def test_uncommitted_edit_is_kept(self):
        self.notes.write_text("notes\nunsaved work\n")
        self.assert_stops_and_keeps(self.notes, "notes\nunsaved work\n")

    def test_uncommitted_edit_the_patch_conflicts_with_is_kept(self):
        self.source.write_text("first\nmy fix\nlast\n")
        self.assert_stops_and_keeps(self.source, "first\nmy fix\nlast\n")

    def test_staged_edit_is_kept(self):
        self.notes.write_text("notes\nstaged work\n")
        self.git("add", "-A")
        self.assert_stops_and_keeps(self.notes, "notes\nstaged work\n")

    def test_existing_local_properties_are_kept_and_used(self):
        settings = "sdk.dir=/my/sdk\nmy.setting=1\n"
        (self.media / "local.properties").write_text(settings)
        self.assert_built(settings)
        self.assertEqual(settings, (self.media / "local.properties").read_text())

    def test_missing_local_properties_name_the_sdk(self):
        self.assert_built(f"sdk.dir={self.env['ANDROID_HOME']}\n")

    def test_building_again_only_replaces_its_own_changes(self):
        settings = f"sdk.dir={self.env['ANDROID_HOME']}\n"
        self.assert_built(settings)
        shutil.rmtree(self.repo / "app")
        self.assert_built(settings)

        # The patched checkout was edited since
        shutil.rmtree(self.repo / "app")
        self.source.write_text("first\npatched\nmy fix\nlast\n")
        self.assert_stops_and_keeps(self.source, "first\npatched\nmy fix\nlast\n")


if __name__ == "__main__":
    unittest.main()
