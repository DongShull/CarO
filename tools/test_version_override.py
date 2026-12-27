"""Reproduce stale self-reports after overriding the installed APK version."""
import subprocess
import unittest

from publish_gitee import ROOT, check_reported_version


class VersionOverrideTest(unittest.TestCase):
    def test_release_override_reaches_every_build_config(self):
        modules = ["base/app", "protocols/hicar/host"] if (ROOT / "base/app/build.gradle.kts").is_file() else ["app"]
        tasks = [":" + module.replace("/", ":") + ":generateReleaseBuildConfig" for module in modules]
        subprocess.run(["./gradlew", *tasks, "--max-workers=3", "-Pcaro.versionName=0.3.412",
                        "-Pcaro.versionCode=3412"], cwd=ROOT, check=True)
        for module in modules:
            directory = ROOT / module / "build/generated/source/buildConfig/release"
            config, = directory.rglob("BuildConfig.java")
            check_reported_version(config, "0.3.412", 3412)


if __name__ == "__main__":
    unittest.main()
