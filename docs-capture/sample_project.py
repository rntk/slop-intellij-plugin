"""Writes the sample project's .idea files and the IDE profile, so nothing is imported or asked on the first start."""

import subprocess
import sys
from pathlib import Path

HEADER = '<?xml version="1.0" encoding="UTF-8"?>\n'


def write(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(HEADER + text + "\n", encoding="utf-8")


def project_files(sample: Path, ide: Path) -> None:
    idea = sample / ".idea"
    write(
        idea / "modules.xml",
        '<project version="4"><component name="ProjectModuleManager"><modules>'
        '<module fileurl="file://$PROJECT_DIR$/.idea/insight-workbench.iml" filepath="$PROJECT_DIR$/.idea/insight-workbench.iml" />'
        "</modules></component></project>",
    )
    write(
        idea / "insight-workbench.iml",
        '<module type="JAVA_MODULE" version="4"><component name="NewModuleRootManager" inherit-compiler-output="true">'
        '<exclude-output /><content url="file://$MODULE_DIR$">'
        '<sourceFolder url="file://$MODULE_DIR$/src/main/kotlin" isTestSource="false" />'
        '<sourceFolder url="file://$MODULE_DIR$/src/main/resources" type="java-resource" />'
        '<sourceFolder url="file://$MODULE_DIR$/src/test/kotlin" isTestSource="true" />'
        '</content><orderEntry type="inheritedJdk" /><orderEntry type="sourceFolder" forTests="false" />'
        '<orderEntry type="library" name="platform" level="project" /></component></module>',
    )
    # The IDE's own jars stand in for the platform SDK that Gradle would download again.
    jars = [ide / "plugins/Kotlin/kotlinc/lib/kotlin-stdlib.jar"]
    for folder in ("lib", "plugins/java/lib", "plugins/vcs-git/lib"):
        jars += sorted((ide / folder).glob("*.jar"))
    write(
        idea / "libraries/platform.xml",
        '<component name="libraryTable"><library name="platform"><CLASSES>'
        + "".join(f'<root url="jar://{jar}!/" />' for jar in jars)
        + "</CLASSES><JAVADOC /><SOURCES /></library></component>",
    )
    write(
        idea / "misc.xml",
        '<project version="4"><component name="ProjectRootManager" version="2" languageLevel="JDK_21" project-jdk-name="21" '
        'project-jdk-type="JavaSDK"><output url="file://$PROJECT_DIR$/out" /></component></project>',
    )
    write(
        idea / "vcs.xml",
        '<project version="4"><component name="VcsDirectoryMappings"><mapping directory="$PROJECT_DIR$" vcs="Git" /></component></project>',
    )
    (sample / ".git/info/exclude").write_text(".idea/\n.insight/\nout/\n", encoding="utf-8")


def jdk_table(java_home: Path) -> str:
    listing = subprocess.run([java_home / "bin/java", "--list-modules"], capture_output=True, text=True, check=True)
    roots = "".join(
        f'<root type="simple" url="jrt://{java_home}!/{module.split("@")[0]}" />' for module in listing.stdout.split()
    )
    return (
        '<application><component name="ProjectJdkTable"><jdk version="2"><name value="21" /><type value="JavaSDK" />'
        f'<version value="java version &quot;21&quot;" /><homePath value="{java_home}" /><roots>'
        '<annotationsPath><root type="composite" /></annotationsPath>'
        f'<classPath><root type="composite">{roots}</root></classPath>'
        '<javadocPath><root type="composite" /></javadocPath><sourcePath><root type="composite" /></sourcePath>'
        "</roots><additional /></jdk></component></application>"
    )


def profile(config: Path, java_home: Path) -> None:
    write(config / "options/jdk.table.xml", jdk_table(java_home))
    # Balloons would cover the views being captured.
    write(
        config / "options/notifications.xml",
        '<application><component name="NotificationConfiguration" showBalloons="false" systemNotifications="false" /></application>',
    )


def steady_caret(config: Path) -> None:
    # A blinking caret would keep driver.settle() waiting, and differ from capture to capture.
    write(
        config / "options/editor.xml",
        '<application><component name="EditorSettings"><option name="IS_CARET_BLINKING" value="false" /></component></application>',
    )


def disabled_plugins(config: Path) -> None:
    # Air opens its own page on the first start and adds agent controls that are unrelated to this plugin.
    (config / "disabled_plugins.txt").write_text("com.intellij.air\n", encoding="utf-8")


def consents(home: Path) -> None:
    """Keeps the IDE from sending error reports or usage statistics, unless this machine already has a choice."""
    path = home / ".local/share/JetBrains/consentOptions/accepted"
    if not path.exists():
        path.parent.mkdir(parents=True, exist_ok=True)
        # id:version:accepted:time; 0 means declined.
        path.write_text("ea.auto.report:1.1:0:1798475472432;rsch.send.usage.stat:1.1:0:1798475472432", encoding="utf-8")


if __name__ == "__main__":
    sample_dir, ide_dir, profile_dir, java = map(Path, sys.argv[1:5])
    project_files(sample_dir, ide_dir)
    profile(profile_dir / "config", java)
    steady_caret(profile_dir / "config")
    disabled_plugins(profile_dir / "config")
    consents(Path.home())
