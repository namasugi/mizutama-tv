#!/usr/bin/env python3
"""Unit tests for AndroidTV/distribution/stage_release.py.

All tests mock `subprocess.run` so no external `apksigner` or `aapt` binaries
are ever executed.
"""

from __future__ import annotations

import contextlib
import hashlib
import io
import json
import os
from pathlib import Path
import stat
import subprocess
import sys
import tempfile
from typing import Callable, List, Optional
import unittest
from unittest import mock

DIST_DIR = str(Path(__file__).resolve().parent)
if DIST_DIR not in sys.path:
    sys.path.insert(0, DIST_DIR)

import stage_release  # noqa: E402


EXPECTED_SIGNER = "a1" * 32
OTHER_SIGNER = "b2" * 32
DEFAULT_BASE_URL = "https://updates.example.org/mizutama/tv/"
SECRET_LIKE_DN = "CN=Release Private Holder, O=Example Org, C=JP"
DEBUG_DN = "CN=Android Debug, O=Android, C=US"


def make_apksigner_output(
    *,
    header: str = "Verifies",
    v1: bool = False,
    v2: bool = True,
    v3: Optional[bool] = False,
    v31: Optional[bool] = None,
    signer_count: int = 1,
    dn: str = SECRET_LIKE_DN,
    sha256: str = EXPECTED_SIGNER,
    extra_lines: Optional[List[str]] = None,
) -> str:
    lines: List[str] = []
    if header:
        lines.append(header)
    lines.append(f"Verified using v1 scheme (JAR signing): {'true' if v1 else 'false'}")
    lines.append(
        f"Verified using v2 scheme (APK Signature Scheme v2): {'true' if v2 else 'false'}"
    )
    if v3 is not None:
        lines.append(
            f"Verified using v3 scheme (APK Signature Scheme v3): {'true' if v3 else 'false'}"
        )
    if v31 is not None:
        lines.append(
            f"Verified using v3.1 scheme (APK Signature Scheme v3.1): {'true' if v31 else 'false'}"
        )
    lines.append("Verified for SourceStamp: false")
    lines.append(f"Number of signers: {signer_count}")
    lines.append(f"Signer #1 certificate DN: {dn}")
    lines.append(f"Signer #1 certificate SHA-256 digest: {sha256}")
    lines.append("Signer #1 key algorithm: RSA")
    lines.append("Signer #1 key size (bits): 2048")
    if extra_lines:
        lines.extend(extra_lines)
    return "\n".join(lines) + "\n"


def make_badging_output(
    *,
    package_name: str = "com.tamako.mizutama.tv",
    version_code: str = "2",
    version_name: str = "1.1",
    min_sdk: str = "31",
    target_sdk: str = "35",
    permissions: Optional[List[str]] = None,
    split: Optional[str] = None,
    debuggable: bool = False,
    permission_extras: Optional[dict] = None,
    extra_lines: Optional[List[str]] = None,
) -> str:
    pkg_parts = [
        f"name='{package_name}'",
        f"versionCode='{version_code}'",
        f"versionName='{version_name}'",
    ]
    if split is not None:
        pkg_parts.append(f"split='{split}'")
    lines = [
        f"package: {' '.join(pkg_parts)}",
        f"sdkVersion:'{min_sdk}'",
        f"targetSdkVersion:'{target_sdk}'",
    ]
    perms = (
        sorted(stage_release.REQUIRED_PERMISSIONS)
        if permissions is None
        else permissions
    )
    extras = permission_extras or {}
    for perm in perms:
        suffix = f" {extras[perm]}" if perm in extras else ""
        lines.append(f"uses-permission: name='{perm}'{suffix}")
    lines.append("application-label:'Mizutama TV'")
    if debuggable:
        lines.append("application-debuggable")
    if extra_lines:
        lines.extend(extra_lines)
    return "\n".join(lines) + "\n"


def make_xmltree_output(
    *,
    package_name: str = "com.tamako.mizutama.tv",
    version_code: int = 2,
    version_name: str = "1.1",
    min_sdk: int = 31,
    target_sdk: int = 35,
    permissions: Optional[List[str]] = None,
    permission_max_sdk: Optional[dict] = None,
    debuggable_raw: Optional[str] = "(type 0x12)0x0",
    test_only_raw: Optional[str] = "(type 0x12)0x0",
    manifest_extra_attrs: Optional[List[str]] = None,
    update_base_entries: Optional[List[str]] = None,
    app_extra_meta: Optional[List[str]] = None,
) -> str:
    lines = [
        "N: android=http://schemas.android.com/apk/res/android",
        "  E: manifest (line=2)",
        f"    A: android:versionCode(0x0101021b)=(type 0x10){hex(version_code)}",
        f'    A: android:versionName(0x0101021c)="{version_name}" (Raw: "{version_name}")',
        f'    A: package="{package_name}" (Raw: "{package_name}")',
    ]
    if manifest_extra_attrs:
        for attr in manifest_extra_attrs:
            lines.append(f"    A: {attr}")
    lines.extend(
        [
            "    E: uses-sdk (line=7)",
            f"      A: android:minSdkVersion(0x0101020c)=(type 0x10){hex(min_sdk)}",
            f"      A: android:targetSdkVersion(0x01010270)=(type 0x10){hex(target_sdk)}",
        ]
    )
    perms = (
        sorted(stage_release.REQUIRED_PERMISSIONS)
        if permissions is None
        else permissions
    )
    max_sdks = permission_max_sdk or {}
    for perm in perms:
        lines.append("    E: uses-permission (line=10)")
        lines.append(f'      A: android:name(0x01010003)="{perm}" (Raw: "{perm}")')
        if perm in max_sdks:
            lines.append(
                f"      A: android:maxSdkVersion(0x01010271)=(type 0x10){hex(max_sdks[perm])}"
            )
    lines.append("    E: application (line=20)")
    if debuggable_raw is not None:
        lines.append(f"      A: android:debuggable(0x0101000f)={debuggable_raw}")
    if test_only_raw is not None:
        lines.append(f"      A: android:testOnly(0x01010272)={test_only_raw}")
    if update_base_entries is None:
        update_base_entries = [
            f'      E: meta-data (line=30)\n'
            f'        A: android:name(0x01010003)="{stage_release.UPDATE_BASE_META_NAME}" '
            f'(Raw: "{stage_release.UPDATE_BASE_META_NAME}")\n'
            f'        A: android:value(0x01010024)="{DEFAULT_BASE_URL}" '
            f'(Raw: "{DEFAULT_BASE_URL}")'
        ]
    lines.extend(update_base_entries)
    if app_extra_meta:
        lines.extend(app_extra_meta)
    return "\n".join(lines) + "\n"


def make_previous_json(
    *,
    schema: object = 1,
    package_name: object = "com.tamako.mizutama.tv",
    version_code: object = 1,
    version_name: object = "1.0",
    min_sdk: object = 31,
    size: object = 100,
    sha256: object = "00" * 32,
) -> bytes:
    obj = {
        "schema": schema,
        "packageName": package_name,
        "versionCode": version_code,
        "versionName": version_name,
        "minSdk": min_sdk,
        "size": size,
        "sha256": sha256,
    }
    return (json.dumps(obj, separators=(",", ":")) + "\n").encode("utf-8")


class StageReleaseTestBase(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        self.build_tools = self.root / "build-tools"
        self.build_tools.mkdir()
        for tool in ("apksigner", "aapt"):
            p = self.build_tools / tool
            p.write_text("#!/bin/sh\nexit 1\n", encoding="utf-8")
            p.chmod(p.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)

        self.apk_bytes = b"PK\x03\x04fake-apk-payload-for-offline-test"
        self.apk_sha256 = hashlib.sha256(self.apk_bytes).hexdigest()
        self.apk_path = self.root / "signed.apk"
        self.apk_path.write_bytes(self.apk_bytes)

        self.stage_parent = self.root / "stage-parent"
        self.stage_parent.mkdir()
        self.out_path = self.stage_parent / "release-out"

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _make_runner(
        self,
        *,
        apksigner_out: Optional[str] = None,
        badging_out: Optional[str] = None,
        xmltree_out: Optional[str] = None,
        apksigner_rc: int = 0,
        badging_rc: int = 0,
        xmltree_rc: int = 0,
        on_call: Optional[Callable[[List[str]], None]] = None,
    ) -> tuple[Callable[..., subprocess.CompletedProcess], List[tuple[List[str], dict]]]:
        calls: List[tuple[List[str], dict]] = []
        sig_text = make_apksigner_output() if apksigner_out is None else apksigner_out
        bad_text = make_badging_output() if badging_out is None else badging_out
        xml_text = make_xmltree_output() if xmltree_out is None else xmltree_out

        def _fake_run(argv, **kwargs):
            cmd = list(argv)
            calls.append((cmd, dict(kwargs)))
            if on_call is not None:
                on_call(cmd)
            exe = os.path.basename(cmd[0])
            if exe == "apksigner":
                return subprocess.CompletedProcess(cmd, apksigner_rc, sig_text, "")
            if exe == "aapt" and len(cmd) >= 3 and cmd[1] == "dump" and cmd[2] == "badging":
                return subprocess.CompletedProcess(cmd, badging_rc, bad_text, "")
            if exe == "aapt" and len(cmd) >= 3 and cmd[1] == "dump" and cmd[2] == "xmltree":
                return subprocess.CompletedProcess(cmd, xmltree_rc, xml_text, "")
            raise AssertionError(f"Unexpected subprocess command: {cmd}")

        return _fake_run, calls

    def _run_cli(
        self,
        *,
        fake_run,
        apk: Optional[Path] = None,
        out: Optional[Path] = None,
        signer: str = EXPECTED_SIGNER,
        base_url: Optional[str] = DEFAULT_BASE_URL,
        github_repo: Optional[str] = None,
        first: bool = True,
        previous: Optional[Path] = None,
    ) -> tuple[int, str, str]:
        argv = [
            "--apk",
            str(self.apk_path if apk is None else apk),
            "--out",
            str(self.out_path if out is None else out),
            "--build-tools",
            str(self.build_tools),
            "--signer-sha256",
            signer,
        ]
        if base_url is not None:
            argv.extend(["--base-url", base_url])
        if github_repo is not None:
            argv.extend(["--github-repo", github_repo])
        if previous is not None:
            argv.extend(["--previous", str(previous)])
        elif first:
            argv.append("--first")

        stdout_buf = io.StringIO()
        stderr_buf = io.StringIO()
        with mock.patch("stage_release.subprocess.run", side_effect=fake_run):
            with contextlib.redirect_stdout(stdout_buf), contextlib.redirect_stderr(stderr_buf):
                rc = stage_release.main(argv)
        return rc, stdout_buf.getvalue(), stderr_buf.getvalue()

    def _assert_no_leftovers(self) -> None:
        self.assertEqual(list(self.stage_parent.iterdir()), [])


class StageReleaseSuccessTests(StageReleaseTestBase):
    def test_first_release_success_layout_and_copy_isolation(self) -> None:
        inspected_paths: List[Path] = []

        def _check_copy(cmd: List[str]) -> None:
            exe = os.path.basename(cmd[0])
            if exe == "apksigner":
                target = Path(cmd[-1])
            elif exe == "aapt" and cmd[2] == "badging":
                target = Path(cmd[3])
            else:
                target = Path(cmd[3])
            inspected_paths.append(target)
            self.assertNotEqual(target.resolve(), self.apk_path.resolve())
            self.assertEqual(target.parent.parent.resolve(), self.stage_parent.resolve())
            self.assertTrue(target.parent.name.startswith(".mizutama-stage-"))
            self.assertEqual(target.read_bytes(), self.apk_bytes)
            # Output directory must not exist before verification completes.
            self.assertFalse(self.out_path.exists())

        fake_run, calls = self._make_runner(on_call=_check_copy)
        rc, out, err = self._run_cli(fake_run=fake_run, signer=EXPECTED_SIGNER.upper())

        self.assertEqual(rc, 0, msg=err)
        self.assertEqual(err, "")
        self.assertEqual(len(calls), 3)
        for _, kwargs in calls:
            self.assertFalse(kwargs.get("shell", False))
            self.assertGreater(kwargs.get("timeout", 0), 0)
        self.assertEqual(len(inspected_paths), 3)
        self.assertEqual(len({p.resolve() for p in inspected_paths}), 1)

        # Exactly latest.json and v2/MizutamaTV.apk must exist, with no leftover temp dirs.
        self.assertEqual(sorted(p.name for p in self.stage_parent.iterdir()), ["release-out"])
        self.assertEqual(sorted(p.name for p in self.out_path.iterdir()), ["latest.json", "v2"])
        version_dir = self.out_path / "v2"
        self.assertEqual([p.name for p in version_dir.iterdir()], ["MizutamaTV.apk"])
        self.assertEqual((version_dir / "MizutamaTV.apk").read_bytes(), self.apk_bytes)

        expected_json = (
            '{"schema":1,"packageName":"com.tamako.mizutama.tv",'
            f'"versionCode":2,"versionName":"1.1","minSdk":31,"size":{len(self.apk_bytes)},'
            f'"sha256":"{self.apk_sha256}"}}\n'
        ).encode("utf-8")
        self.assertEqual((self.out_path / "latest.json").read_bytes(), expected_json)

        self.assertNotIn(SECRET_LIKE_DN, out)
        self.assertIn("v2/MizutamaTV.apk first", out)
        self.assertIn("latest.json", out)

    def test_upgrade_release_with_previous_manifest_and_custom_domain(self) -> None:
        custom_url = "https://cdn-updates.example.org/mizutama/tv/"
        prev_path = self.root / "previous-latest.json"
        prev_path.write_bytes(make_previous_json(version_code=9, version_name="1.9"))

        xml = make_xmltree_output(
            version_code=10,
            version_name="1.10.2",
            target_sdk=36,
            update_base_entries=[
                f'      E: meta-data (line=30)\n'
                f'        A: android:name(0x01010003)="{stage_release.UPDATE_BASE_META_NAME}" '
                f'(Raw: "{stage_release.UPDATE_BASE_META_NAME}")\n'
                f'        A: android:value(0x01010024)="{custom_url}" '
                f'(Raw: "{custom_url}")'
            ],
        )
        fake_run, _ = self._make_runner(
            apksigner_out=make_apksigner_output(v1=True, v2=False, v3=True, v31=True),
            badging_out=make_badging_output(
                version_code="10",
                version_name="1.10.2",
                target_sdk="36",
            ),
            xmltree_out=xml,
        )
        rc, _, err = self._run_cli(
            fake_run=fake_run,
            base_url=custom_url,
            first=False,
            previous=prev_path,
        )
        self.assertEqual(rc, 0, msg=err)
        self.assertTrue((self.out_path / "v10" / "MizutamaTV.apk").is_file())
        parsed = json.loads((self.out_path / "latest.json").read_text("utf-8"))
        self.assertEqual(parsed["versionCode"], 10)
        self.assertEqual(parsed["versionName"], "1.10.2")


class StageReleaseValidationFailureTests(StageReleaseTestBase):
    def test_signer_sha256_mismatch_hides_cert_info(self) -> None:
        fake_run, _ = self._make_runner(
            apksigner_out=make_apksigner_output(sha256=OTHER_SIGNER)
        )
        rc, out, err = self._run_cli(fake_run=fake_run)
        self.assertEqual(rc, 1)
        self.assertEqual(out, "")
        self.assertIn("SHA-256", err)
        self.assertNotIn(SECRET_LIKE_DN, err)
        self.assertNotIn(OTHER_SIGNER, err)
        self.assertNotIn(EXPECTED_SIGNER, err)
        self._assert_no_leftovers()

    def test_debug_certificate_rejected_without_leaking_dn(self) -> None:
        fake_run, _ = self._make_runner(
            apksigner_out=make_apksigner_output(dn=DEBUG_DN)
        )
        rc, _, err = self._run_cli(fake_run=fake_run)
        self.assertEqual(rc, 1)
        self.assertIn("Debug", err)
        self.assertNotIn("O=Android", err)
        self._assert_no_leftovers()

    def test_multiple_signers_and_v1_only_rejected(self) -> None:
        for sig_out in (
            make_apksigner_output(signer_count=2),
            make_apksigner_output(signer_count=0),
            make_apksigner_output(v1=True, v2=False, v3=False),
            make_apksigner_output(header="DOES NOT VERIFY"),
            make_apksigner_output(extra_lines=["Signer #2 certificate DN: CN=Other"]),
        ):
            with self.subTest(sig_out=sig_out.splitlines()[0]):
                fake_run, _ = self._make_runner(apksigner_out=sig_out)
                rc, _, _ = self._run_cli(fake_run=fake_run)
                self.assertEqual(rc, 1)
                self._assert_no_leftovers()

    def test_package_version_and_sdk_rejections(self) -> None:
        cases = [
            (
                "wrong_package",
                make_badging_output(package_name="com.example.other"),
                make_xmltree_output(package_name="com.example.other"),
            ),
            (
                "version_code_zero",
                make_badging_output(version_code="0"),
                make_xmltree_output(version_code=0),
            ),
            (
                "version_code_too_high",
                make_badging_output(version_code="2100000001"),
                make_xmltree_output(version_code=2100000001),
            ),
            (
                "version_code_leading_zero",
                make_badging_output(version_code="02"),
                make_xmltree_output(version_code=2),
            ),
            (
                "version_name_single_segment",
                make_badging_output(version_name="1"),
                make_xmltree_output(version_name="1"),
            ),
            (
                "version_name_four_segments",
                make_badging_output(version_name="1.2.3.4"),
                make_xmltree_output(version_name="1.2.3.4"),
            ),
            (
                "version_name_suffix",
                make_badging_output(version_name="1.2-rc1"),
                make_xmltree_output(version_name="1.2-rc1"),
            ),
            (
                "min_sdk_30",
                make_badging_output(min_sdk="30"),
                make_xmltree_output(min_sdk=30),
            ),
            (
                "min_sdk_32",
                make_badging_output(min_sdk="32"),
                make_xmltree_output(min_sdk=32),
            ),
            (
                "target_sdk_34",
                make_badging_output(target_sdk="34"),
                make_xmltree_output(target_sdk=34),
            ),
            (
                "xmltree_mismatch_version",
                make_badging_output(version_code="2"),
                make_xmltree_output(version_code=3),
            ),
        ]
        for name, bad, xml in cases:
            with self.subTest(case=name):
                fake_run, _ = self._make_runner(badging_out=bad, xmltree_out=xml)
                rc, _, _ = self._run_cli(fake_run=fake_run)
                self.assertEqual(rc, 1)
                self._assert_no_leftovers()

    def test_missing_permission_and_max_sdk_rejected(self) -> None:
        all_perms = sorted(stage_release.REQUIRED_PERMISSIONS)
        for missing in all_perms:
            remaining = [p for p in all_perms if p != missing]
            with self.subTest(missing=missing):
                fake_run, _ = self._make_runner(
                    badging_out=make_badging_output(permissions=remaining),
                    xmltree_out=make_xmltree_output(permissions=remaining),
                )
                rc, _, err = self._run_cli(fake_run=fake_run)
                self.assertEqual(rc, 1)
                self.assertIn(missing, err)
                self._assert_no_leftovers()

        capped = "android.permission.REQUEST_INSTALL_PACKAGES"
        fake_run, _ = self._make_runner(
            badging_out=make_badging_output(
                permission_extras={capped: "maxSdkVersion='34'"}
            ),
            xmltree_out=make_xmltree_output(permission_max_sdk={capped: 34}),
        )
        rc, _, _ = self._run_cli(fake_run=fake_run)
        self.assertEqual(rc, 1)
        self._assert_no_leftovers()

    def test_debuggable_test_only_and_split_apk_rejected(self) -> None:
        cases = [
            (
                "badging_debuggable",
                make_badging_output(debuggable=True),
                make_xmltree_output(),
            ),
            (
                "xml_debuggable_true",
                make_badging_output(),
                make_xmltree_output(debuggable_raw="(type 0x12)0xffffffff"),
            ),
            (
                "xml_debuggable_ref",
                make_badging_output(),
                make_xmltree_output(debuggable_raw="@0x7f040001"),
            ),
            (
                "xml_test_only_true",
                make_badging_output(),
                make_xmltree_output(test_only_raw="(type 0x12)0xffffffff"),
            ),
            (
                "xml_test_only_ref",
                make_badging_output(),
                make_xmltree_output(test_only_raw="@0x7f040002"),
            ),
            (
                "badging_split",
                make_badging_output(split="config.arm64_v8a"),
                make_xmltree_output(),
            ),
            (
                "xml_split_attr",
                make_badging_output(),
                make_xmltree_output(
                    manifest_extra_attrs=['split="config.arm64_v8a" (Raw: "config.arm64_v8a")']
                ),
            ),
            (
                "xml_is_feature_split",
                make_badging_output(),
                make_xmltree_output(
                    manifest_extra_attrs=["android:isFeatureSplit(0x0101055b)=(type 0x12)0xffffffff"]
                ),
            ),
            (
                "xml_is_split_required",
                make_badging_output(),
                make_xmltree_output(
                    manifest_extra_attrs=["android:isSplitRequired(0x01010591)=(type 0x12)0xffffffff"]
                ),
            ),
            (
                "xml_vending_splits_required",
                make_badging_output(),
                make_xmltree_output(
                    app_extra_meta=[
                        '      E: meta-data (line=40)\n'
                        '        A: android:name(0x01010003)="com.android.vending.splits.required" '
                        '(Raw: "com.android.vending.splits.required")\n'
                        '        A: android:value(0x01010024)=(type 0x12)0xffffffff'
                    ]
                ),
            ),
            (
                "xml_vending_splits_present",
                make_badging_output(),
                make_xmltree_output(
                    app_extra_meta=[
                        '      E: meta-data (line=40)\n'
                        '        A: android:name(0x01010003)="com.android.vending.splits" '
                        '(Raw: "com.android.vending.splits")\n'
                        '        A: android:resource(0x01010025)=@0x7f120001'
                    ]
                ),
            ),
        ]
        for name, bad, xml in cases:
            with self.subTest(case=name):
                fake_run, _ = self._make_runner(badging_out=bad, xmltree_out=xml)
                rc, _, _ = self._run_cli(fake_run=fake_run)
                self.assertEqual(rc, 1)
                self._assert_no_leftovers()

    def test_update_base_metadata_validation(self) -> None:
        meta_block = (
            '      E: meta-data (line=30)\n'
            f'        A: android:name(0x01010003)="{stage_release.UPDATE_BASE_META_NAME}" '
            f'(Raw: "{stage_release.UPDATE_BASE_META_NAME}")\n'
            '        A: android:value(0x01010024)="{val}" (Raw: "{val}")'
        )
        cases = [
            ("missing", []),
            ("wrong_url", [meta_block.format(val="https://other.example.org/mizutama/tv/")]),
            (
                "resource_ref_value",
                [
                    '      E: meta-data (line=30)\n'
                    f'        A: android:name(0x01010003)="{stage_release.UPDATE_BASE_META_NAME}" '
                    f'(Raw: "{stage_release.UPDATE_BASE_META_NAME}")\n'
                    '        A: android:value(0x01010024)=@0x7f0d0001'
                ],
            ),
            (
                "android_resource_attr",
                [
                    '      E: meta-data (line=30)\n'
                    f'        A: android:name(0x01010003)="{stage_release.UPDATE_BASE_META_NAME}" '
                    f'(Raw: "{stage_release.UPDATE_BASE_META_NAME}")\n'
                    '        A: android:resource(0x01010025)=@0x7f0d0001'
                ],
            ),
            (
                "duplicate",
                [
                    meta_block.format(val=DEFAULT_BASE_URL),
                    meta_block.format(val=DEFAULT_BASE_URL),
                ],
            ),
        ]
        for name, entries in cases:
            with self.subTest(case=name):
                fake_run, _ = self._make_runner(
                    xmltree_out=make_xmltree_output(update_base_entries=entries)
                )
                rc, _, _ = self._run_cli(fake_run=fake_run)
                self.assertEqual(rc, 1)
                self._assert_no_leftovers()

    def test_base_url_and_signer_arg_validation(self) -> None:
        bad_urls = [
            "http://updates.example.org/mizutama/tv/",
            "https://localhost/mizutama/tv/",
            "https://192.0.2.1/mizutama/tv/",
            "https://updates.example.org:443/mizutama/tv/",
            "https://user@updates.example.org/mizutama/tv/",
            "https://updates.example.org/mizutama/tv/?x=1",
            "https://updates.example.org/mizutama/tv/?",
            "https://updates.example.org/mizutama/tv/#frag",
            "https://updates.example.org/mizutama/tv/#",
            "https://updates.example.org/mizutama/tv",
            "https://updates.example.org/other/",
            "https://例.example.org/mizutama/tv/",
            "https://" + ("a" * 60 + ".") * 5 + "example.com/mizutama/tv/",
        ]
        fake_run, calls = self._make_runner()
        for url in bad_urls:
            with self.subTest(url=url):
                rc, _, _ = self._run_cli(fake_run=fake_run, base_url=url)
                self.assertEqual(rc, 1)
                self.assertEqual(calls, [])
                self._assert_no_leftovers()

        for bad_signer in ("abc", "g" * 64, "a1:" * 31 + "a1"):
            with self.subTest(signer=bad_signer):
                rc, _, _ = self._run_cli(fake_run=fake_run, signer=bad_signer)
                self.assertEqual(rc, 1)
                self.assertEqual(calls, [])
                self._assert_no_leftovers()

    def test_downgrade_same_version_and_bad_previous_manifest(self) -> None:
        fake_run, _ = self._make_runner()
        for bad_vc in (2, 3):
            prev = self.root / f"prev-{bad_vc}.json"
            prev.write_bytes(make_previous_json(version_code=bad_vc))
            with self.subTest(prev_vc=bad_vc):
                rc, _, _ = self._run_cli(fake_run=fake_run, first=False, previous=prev)
                self.assertEqual(rc, 1)
                self._assert_no_leftovers()

        bad_payloads = [
            ("oversized", b"{" + b" " * 4096 + b"}"),
            ("wrong_order", b'{"packageName":"com.tamako.mizutama.tv","schema":1,"versionCode":1,"versionName":"1.0","minSdk":31,"size":10,"sha256":"' + b"0" * 64 + b'"}\n'),
            ("extra_key", b'{"schema":1,"packageName":"com.tamako.mizutama.tv","versionCode":1,"versionName":"1.0","minSdk":31,"size":10,"sha256":"' + b"0" * 64 + b'","x":1}\n'),
            ("duplicate_key", b'{"schema":1,"schema":1,"packageName":"com.tamako.mizutama.tv","versionCode":1,"versionName":"1.0","minSdk":31,"size":10,"sha256":"' + b"0" * 64 + b'"}\n'),
            ("bool_as_int", make_previous_json(schema=True)),
            ("float_as_int", make_previous_json(version_code=1.0)),
            ("upper_sha256", make_previous_json(sha256="AA" * 32)),
            ("wrong_min_sdk", make_previous_json(min_sdk=30)),
            ("wrong_package", make_previous_json(package_name="com.example.bad")),
            ("nan_constant", b'{"schema":1,"packageName":"com.tamako.mizutama.tv","versionCode":NaN,"versionName":"1.0","minSdk":31,"size":10,"sha256":"' + b"0" * 64 + b'"}\n'),
        ]
        for label, payload in bad_payloads:
            prev = self.root / f"prev-{label}.json"
            prev.write_bytes(payload)
            with self.subTest(label=label):
                rc, _, _ = self._run_cli(fake_run=fake_run, first=False, previous=prev)
                self.assertEqual(rc, 1)
                self._assert_no_leftovers()

    def test_size_symlink_existing_out_and_tamper_detection(self) -> None:
        fake_run, calls = self._make_runner()

        # Empty APK
        empty_apk = self.root / "empty.apk"
        empty_apk.write_bytes(b"")
        rc, _, _ = self._run_cli(fake_run=fake_run, apk=empty_apk)
        self.assertEqual(rc, 1)
        self.assertEqual(calls, [])
        self._assert_no_leftovers()

        # Oversized APK (limit patched to avoid writing 32 MiB to disk)
        big_apk = self.root / "big.apk"
        big_apk.write_bytes(b"x" * 11)
        with mock.patch.object(stage_release, "MAX_APK_SIZE", 10):
            rc, _, _ = self._run_cli(fake_run=fake_run, apk=big_apk)
        self.assertEqual(rc, 1)
        self.assertEqual(calls, [])
        self._assert_no_leftovers()

        # Symlink APK input
        link_apk = self.root / "link.apk"
        os.symlink(self.apk_path, link_apk)
        rc, _, _ = self._run_cli(fake_run=fake_run, apk=link_apk)
        self.assertEqual(rc, 1)
        self.assertEqual(calls, [])
        self._assert_no_leftovers()

        # Symlink previous manifest input
        prev_real = self.root / "prev-real.json"
        prev_real.write_bytes(make_previous_json())
        prev_link = self.root / "prev-link.json"
        os.symlink(prev_real, prev_link)
        rc, _, _ = self._run_cli(fake_run=fake_run, first=False, previous=prev_link)
        self.assertEqual(rc, 1)
        self.assertEqual(calls, [])
        self._assert_no_leftovers()

        # Existing empty --out directory must be rejected
        existing_out = self.root / "existing-empty"
        existing_out.mkdir()
        rc, _, _ = self._run_cli(fake_run=fake_run, out=existing_out)
        self.assertEqual(rc, 1)
        self.assertTrue(existing_out.is_dir())
        self.assertEqual(list(existing_out.iterdir()), [])
        self.assertEqual(calls, [])

        # Existing broken symlink at --out must be rejected
        broken_out = self.root / "broken-out"
        os.symlink(self.root / "does-not-exist", broken_out)
        rc, _, _ = self._run_cli(fake_run=fake_run, out=broken_out)
        self.assertEqual(rc, 1)
        self.assertTrue(broken_out.is_symlink())

        # Tampering with staged APK during verification must abort with no leftovers
        def _tamper(cmd: List[str]) -> None:
            if os.path.basename(cmd[0]) == "apksigner":
                Path(cmd[-1]).write_bytes(self.apk_bytes + b"TAMPER")

        tamper_run, _ = self._make_runner(on_call=_tamper)
        rc, _, err = self._run_cli(fake_run=tamper_run)
        self.assertEqual(rc, 1)
        self.assertIn("changed during verification", err)
        self._assert_no_leftovers()

    def test_tool_failure_timeout_and_malformed_xmltree(self) -> None:
        fail_run, _ = self._make_runner(apksigner_rc=1)
        rc, _, err = self._run_cli(fake_run=fail_run)
        self.assertEqual(rc, 1)
        self.assertIn("exit code 1", err)
        self._assert_no_leftovers()

        def _timeout(*_args, **_kwargs):
            raise subprocess.TimeoutExpired(cmd=["apksigner"], timeout=60)

        rc, _, err = self._run_cli(fake_run=_timeout)
        self.assertEqual(rc, 1)
        self.assertIn("timed out", err)
        self._assert_no_leftovers()

        bad_xml_run, _ = self._make_runner(xmltree_out="not valid xmltree\n")
        rc, _, _ = self._run_cli(fake_run=bad_xml_run)
        self.assertEqual(rc, 1)
        self._assert_no_leftovers()

    def test_previous_and_first_are_mutually_exclusive_and_required(self) -> None:
        prev = self.root / "prev.json"
        prev.write_bytes(make_previous_json())
        fake_run, calls = self._make_runner()

        with contextlib.redirect_stderr(io.StringIO()):
            with self.assertRaises(SystemExit) as ctx_none:
                self._run_cli(fake_run=fake_run, first=False, previous=None)
        self.assertNotEqual(ctx_none.exception.code, 0)

        with contextlib.redirect_stderr(io.StringIO()):
            with self.assertRaises(SystemExit) as ctx_both:
                stage_release.main(
                    [
                        "--apk",
                        str(self.apk_path),
                        "--out",
                        str(self.out_path),
                        "--build-tools",
                        str(self.build_tools),
                        "--signer-sha256",
                        EXPECTED_SIGNER,
                        "--base-url",
                        DEFAULT_BASE_URL,
                        "--first",
                        "--previous",
                        str(prev),
                    ]
                )
        self.assertNotEqual(ctx_both.exception.code, 0)
        self.assertEqual(calls, [])


class StageReleaseRegressionTests(StageReleaseTestBase):
    def test_base_url_invalid_authority_and_fqdn_rules(self) -> None:
        with self.assertRaises(stage_release.StageError):
            stage_release.validate_base_url("https://[/mizutama/tv/")

        bad_urls = [
            "https://[/mizutama/tv/",
            "https://Updates.example.org/mizutama/tv/",
            "https://updates.example.org/mizutama/tv/\n",
            "https://updates.example.org/mizutama/tv/\r",
            "https://updates.example.org/mizutama/tv/\t",
            "https://updates.example.org/mizutama/tv/\x00",
            "https://updates.example.org/mizutama/tv/\x7f",
            "https://updates.example.org/mizutama/tv/ ",
            "https://updates.example.org\\@evil.example/mizutama/tv/",
            "https://user:pass@updates.example.org/mizutama/tv/",
            "https://[::1]/mizutama/tv/",
            "https://updates.example.org./mizutama/tv/",
            "https://.updates.example.org/mizutama/tv/",
            "https://-bad.example.org/mizutama/tv/",
            "https://a..example.org/mizutama/tv/",
            "https://0x7f.0x0.0x0.0x1/mizutama/tv/",
            "https://updates.example.org:8443/mizutama/tv/",
            "https://updates.example.org//mizutama/tv/",
            "https://updates.example.org/mizutama/tv/../../other/",
        ]
        fake_run, calls = self._make_runner()
        for url in bad_urls:
            with self.subTest(url=repr(url)):
                rc, out, err = self._run_cli(fake_run=fake_run, base_url=url)
                self.assertEqual(rc, 1)
                self.assertEqual(out, "")
                self.assertTrue(err.startswith("ERROR:"), msg=err)
                self.assertNotIn("Traceback", err)
                self.assertEqual(calls, [])
                self._assert_no_leftovers()

    def test_valid_punycode_base_url_allowed(self) -> None:
        url = "https://xn--bcher-kva.example/mizutama/tv/"
        self.assertEqual(stage_release.validate_base_url(url), url)

    def test_update_base_metadata_nesting_and_aliases(self) -> None:
        update_meta = (
            "        E: meta-data (line=41)\n"
            f'          A: android:name(0x01010003)="{stage_release.UPDATE_BASE_META_NAME}" '
            f'(Raw: "{stage_release.UPDATE_BASE_META_NAME}")\n'
            f'          A: android:value(0x01010024)="{DEFAULT_BASE_URL}" '
            f'(Raw: "{DEFAULT_BASE_URL}")'
        )
        unrelated_nested_meta = (
            "      E: activity (line=40)\n"
            '        A: android:name(0x01010003)=".MainActivity" (Raw: ".MainActivity")\n'
            "        E: meta-data (line=41)\n"
            '          A: android:name(0x01010003)="android.support.PARENT_ACTIVITY" '
            '(Raw: "android.support.PARENT_ACTIVITY")\n'
            '          A: android:value(0x01010024)=".Home" (Raw: ".Home")'
        )
        nested_ns_activity = (
            "      N: app=http://schemas.android.com/apk/res-auto\n"
            "        E: activity (line=40)\n"
            '          A: android:name(0x01010003)=".MainActivity" (Raw: ".MainActivity")'
        )

        for label, extra in (
            ("unrelated_nested_meta", unrelated_nested_meta),
            ("nested_ns_activity", nested_ns_activity),
        ):
            with self.subTest(ok_case=label):
                fake_run, _ = self._make_runner(
                    xmltree_out=make_xmltree_output(app_extra_meta=[extra])
                )
                out_dir = self.stage_parent / f"ok-{label}"
                rc, _, err = self._run_cli(fake_run=fake_run, out=out_dir)
                self.assertEqual(rc, 0, msg=err)

        nested_update_activity = (
            "      E: activity (line=40)\n"
            '        A: android:name(0x01010003)=".MainActivity" (Raw: ".MainActivity")\n'
            f"{update_meta}"
        )
        nested_split_activity = (
            "      E: activity (line=40)\n"
            '        A: android:name(0x01010003)=".MainActivity" (Raw: ".MainActivity")\n'
            "        E: meta-data (line=42)\n"
            '          A: android:name(0x01010003)="com.android.vending.splits" '
            '(Raw: "com.android.vending.splits")\n'
            "          A: android:resource(0x01010025)=@0x7f120001"
        )
        meta_with_child = (
            "      E: meta-data (line=30)\n"
            f'        A: android:name(0x01010003)="{stage_release.UPDATE_BASE_META_NAME}" '
            f'(Raw: "{stage_release.UPDATE_BASE_META_NAME}")\n'
            f'        A: android:value(0x01010024)="{DEFAULT_BASE_URL}" '
            f'(Raw: "{DEFAULT_BASE_URL}")\n'
            "        E: extra (line=31)"
        )
        manifest_level_meta = (
            "    E: meta-data (line=50)\n"
            f'      A: android:name(0x01010003)="{stage_release.UPDATE_BASE_META_NAME}" '
            f'(Raw: "{stage_release.UPDATE_BASE_META_NAME}")\n'
            f'      A: android:value(0x01010024)="{DEFAULT_BASE_URL}" '
            f'(Raw: "{DEFAULT_BASE_URL}")\n'
        )
        base_xml = make_xmltree_output()
        dup_alias_xml = (
            "N: a=http://schemas.android.com/apk/res/android\n"
            + "\n".join(f"  {line}" for line in base_xml.splitlines())
            + "\n"
        ).replace(
            "        A: android:debuggable(0x0101000f)=(type 0x12)0x0",
            "        A: android:debuggable(0x0101000f)=(type 0x12)0x0\n"
            "        A: a:debuggable(0x0101000f)=(type 0x12)0xffffffff",
        )

        bad_xmls = [
            ("only_nested_under_activity", make_xmltree_output(update_base_entries=[], app_extra_meta=[nested_update_activity])),
            ("direct_plus_nested_under_activity", make_xmltree_output(app_extra_meta=[nested_update_activity])),
            ("direct_plus_manifest_level", base_xml + manifest_level_meta),
            ("update_base_with_child", make_xmltree_output(update_base_entries=[meta_with_child])),
            ("nested_split_metadata", make_xmltree_output(app_extra_meta=[nested_split_activity])),
            ("duplicate_android_alias", dup_alias_xml),
        ]
        for label, xml_text in bad_xmls:
            with self.subTest(bad_case=label):
                fake_run, _ = self._make_runner(xmltree_out=xml_text)
                out_dir = self.stage_parent / f"bad-{label}"
                rc, _, err = self._run_cli(fake_run=fake_run, out=out_dir)
                self.assertEqual(rc, 1)
                self.assertTrue(err.startswith("ERROR:"), msg=err)
                self.assertFalse(out_dir.exists())

    def test_version_code_major_validation(self) -> None:
        ok_xml = make_xmltree_output(
            manifest_extra_attrs=["android:versionCodeMajor(0x01010576)=(type 0x10)0x0"]
        )
        ok_bad = make_badging_output().replace(
            "versionName='1.1'", "versionName='1.1' versionCodeMajor='0'"
        )
        fake_run, _ = self._make_runner(badging_out=ok_bad, xmltree_out=ok_xml)
        rc, _, err = self._run_cli(fake_run=fake_run, out=self.stage_parent / "ok-major-0")
        self.assertEqual(rc, 0, msg=err)

        bad_cases = [
            (
                "xml_nonzero",
                make_badging_output(),
                make_xmltree_output(
                    manifest_extra_attrs=["android:versionCodeMajor(0x01010576)=(type 0x10)0x1"]
                ),
            ),
            (
                "xml_ref",
                make_badging_output(),
                make_xmltree_output(
                    manifest_extra_attrs=["android:versionCodeMajor(0x01010576)=@0x7f0a0001"]
                ),
            ),
            (
                "badging_nonzero",
                make_badging_output().replace(
                    "versionName='1.1'", "versionName='1.1' versionCodeMajor='1'"
                ),
                make_xmltree_output(),
            ),
        ]
        for label, bad_text, xml_text in bad_cases:
            with self.subTest(case=label):
                fake_run, _ = self._make_runner(badging_out=bad_text, xmltree_out=xml_text)
                out_dir = self.stage_parent / f"bad-{label}"
                rc, _, err = self._run_cli(fake_run=fake_run, out=out_dir)
                self.assertEqual(rc, 1)
                self.assertTrue(err.startswith("ERROR:"), msg=err)
                self.assertFalse(out_dir.exists())

    def test_existing_output_symlink_to_dir_and_unreadable_files(self) -> None:
        fake_run, calls = self._make_runner()

        real_dir = self.root / "real-out-dir"
        real_dir.mkdir()
        link_out = self.root / "link-out"
        os.symlink(real_dir, link_out)
        for out_arg in (str(link_out), f"{link_out}{os.sep}"):
            with self.subTest(out_arg=out_arg):
                rc, _, err = self._run_cli(fake_run=fake_run, out=out_arg)
                self.assertEqual(rc, 1)
                self.assertTrue(err.startswith("ERROR:"), msg=err)
                self.assertTrue(link_out.is_symlink())
                self.assertEqual(list(real_dir.iterdir()), [])
                self.assertEqual(calls, [])

        missing_apk = self.root / "missing.apk"
        missing_prev = self.root / "missing-prev.json"
        for label, kwargs in (
            ("missing_apk", {"apk": missing_apk}),
            ("missing_prev", {"first": False, "previous": missing_prev}),
            ("dir_as_apk", {"apk": real_dir}),
            ("dir_as_prev", {"first": False, "previous": real_dir}),
        ):
            with self.subTest(case=label):
                rc, _, err = self._run_cli(fake_run=fake_run, **kwargs)
                self.assertEqual(rc, 1)
                self.assertTrue(err.startswith("ERROR:"), msg=err)
                self.assertNotIn("Traceback", err)
                self._assert_no_leftovers()

        prev_real = self.root / "prev-ok.json"
        prev_real.write_bytes(make_previous_json())
        real_open = os.open
        for label, blocked_path, expected_err, cli_kwargs in (
            ("eacces_apk", self.apk_path, "Cannot open --apk file", {}),
            (
                "eacces_prev",
                prev_real,
                "Cannot open --previous file",
                {"first": False, "previous": prev_real},
            ),
        ):
            target_path = os.path.abspath(str(blocked_path))
            denied_paths: List[str] = []

            def _deny_target(path, *args, **kwargs):
                if kwargs.get("dir_fd") is None and isinstance(path, (str, os.PathLike)):
                    raw_path = os.fspath(path)
                    if isinstance(raw_path, str) and os.path.abspath(raw_path) == target_path:
                        denied_paths.append(raw_path)
                        raise PermissionError("denied")
                return real_open(path, *args, **kwargs)

            with self.subTest(case=label):
                with mock.patch("stage_release.os.open", side_effect=_deny_target):
                    rc, _, err = self._run_cli(fake_run=fake_run, **cli_kwargs)
                self.assertEqual(rc, 1)
                self.assertEqual(denied_paths, [target_path])
                self.assertIn(expected_err, err)
                self.assertTrue(err.startswith("ERROR:"), msg=err)
                self.assertNotIn("Traceback", err)
                self._assert_no_leftovers()

        with mock.patch("stage_release.os.mkdir", side_effect=OSError("disk full")):
            rc, _, err = self._run_cli(fake_run=fake_run)
        self.assertEqual(rc, 1)
        self.assertTrue(err.startswith("ERROR:"), msg=err)
        self._assert_no_leftovers()

    def test_invalid_json_previous_and_abnormal_cli_paths(self) -> None:
        fake_run, calls = self._make_runner()
        bad_payloads = [
            ("empty", b""),
            ("invalid_utf8", b"\xff\xfe"),
            ("utf8_bom", b"\xef\xbb\xbf" + make_previous_json()),
            ("truncated", b'{"schema":1'),
            ("array", b"[]"),
            ("null", b"null"),
            ("deeply_nested", b"[" * 2000 + b"]" * 2000),
        ]
        for label, payload in bad_payloads:
            prev = self.root / f"bad-prev-{label}.json"
            prev.write_bytes(payload)
            with self.subTest(payload=label):
                rc, _, err = self._run_cli(fake_run=fake_run, first=False, previous=prev)
                self.assertEqual(rc, 1)
                self.assertTrue(err.startswith("ERROR:"), msg=err)
                self.assertNotIn("Traceback", err)
                self.assertEqual(calls, [])
                self._assert_no_leftovers()

        bad_cli_cases = [
            ("empty_apk", ["--apk", "", "--out", str(self.out_path), "--build-tools", str(self.build_tools), "--signer-sha256", EXPECTED_SIGNER, "--base-url", DEFAULT_BASE_URL, "--first"]),
            ("empty_out", ["--apk", str(self.apk_path), "--out", "", "--build-tools", str(self.build_tools), "--signer-sha256", EXPECTED_SIGNER, "--base-url", DEFAULT_BASE_URL, "--first"]),
            ("dot_out", ["--apk", str(self.apk_path), "--out", ".", "--build-tools", str(self.build_tools), "--signer-sha256", EXPECTED_SIGNER, "--base-url", DEFAULT_BASE_URL, "--first"]),
            ("dotdot_out", ["--apk", str(self.apk_path), "--out", "..", "--build-tools", str(self.build_tools), "--signer-sha256", EXPECTED_SIGNER, "--base-url", DEFAULT_BASE_URL, "--first"]),
            ("root_out", ["--apk", str(self.apk_path), "--out", os.sep, "--build-tools", str(self.build_tools), "--signer-sha256", EXPECTED_SIGNER, "--base-url", DEFAULT_BASE_URL, "--first"]),
            ("trailing_dot_out", ["--apk", str(self.apk_path), "--out", f"{self.stage_parent}{os.sep}x{os.sep}.", "--build-tools", str(self.build_tools), "--signer-sha256", EXPECTED_SIGNER, "--base-url", DEFAULT_BASE_URL, "--first"]),
            ("empty_build_tools", ["--apk", str(self.apk_path), "--out", str(self.out_path), "--build-tools", "", "--signer-sha256", EXPECTED_SIGNER, "--base-url", DEFAULT_BASE_URL, "--first"]),
            ("nul_apk", ["--apk", f"{self.apk_path}\x00", "--out", str(self.out_path), "--build-tools", str(self.build_tools), "--signer-sha256", EXPECTED_SIGNER, "--base-url", DEFAULT_BASE_URL, "--first"]),
            ("nul_out", ["--apk", str(self.apk_path), "--out", f"{self.out_path}\x00", "--build-tools", str(self.build_tools), "--signer-sha256", EXPECTED_SIGNER, "--base-url", DEFAULT_BASE_URL, "--first"]),
            ("nul_signer", ["--apk", str(self.apk_path), "--out", str(self.out_path), "--build-tools", str(self.build_tools), "--signer-sha256", f"{EXPECTED_SIGNER}\x00", "--base-url", DEFAULT_BASE_URL, "--first"]),
        ]
        for label, argv in bad_cli_cases:
            with self.subTest(cli=label):
                out_buf, err_buf = io.StringIO(), io.StringIO()
                with mock.patch("stage_release.subprocess.run", side_effect=fake_run):
                    with contextlib.redirect_stdout(out_buf), contextlib.redirect_stderr(err_buf):
                        rc = stage_release.main(argv)
                self.assertEqual(rc, 1)
                self.assertTrue(err_buf.getvalue().startswith("ERROR:"), msg=err_buf.getvalue())
                self.assertNotIn("Traceback", err_buf.getvalue())
                self.assertEqual(calls, [])
                self._assert_no_leftovers()


class StageReleaseGitHubRepoTests(StageReleaseTestBase):
    @staticmethod
    def _make_update_base_entry(value: str) -> str:
        return (
            "      E: meta-data (line=30)\n"
            f'        A: android:name(0x01010003)="{stage_release.UPDATE_BASE_META_NAME}" '
            f'(Raw: "{stage_release.UPDATE_BASE_META_NAME}")\n'
            f'        A: android:value(0x01010024)="{value}" '
            f'(Raw: "{value}")'
        )

    def test_github_repo_first_and_upgrade_success_preserves_case_and_output(self) -> None:
        repo = "My-Org1/Mizutama_TV.App-2"
        expected_base = f"https://github.com/{repo}/releases/"
        xml = make_xmltree_output(
            update_base_entries=[self._make_update_base_entry(expected_base)]
        )
        fake_run, calls = self._make_runner(xmltree_out=xml)
        rc, out, err = self._run_cli(
            fake_run=fake_run, base_url=None, github_repo=repo
        )

        self.assertEqual(rc, 0, msg=err)
        self.assertEqual(err, "")
        self.assertEqual(len(calls), 3)
        self.assertEqual(sorted(p.name for p in self.stage_parent.iterdir()), ["release-out"])
        self.assertEqual(sorted(p.name for p in self.out_path.iterdir()), ["latest.json", "v2"])
        version_dir = self.out_path / "v2"
        self.assertEqual([p.name for p in version_dir.iterdir()], ["MizutamaTV.apk"])
        self.assertEqual((version_dir / "MizutamaTV.apk").read_bytes(), self.apk_bytes)

        expected_json = (
            '{"schema":1,"packageName":"com.tamako.mizutama.tv",'
            f'"versionCode":2,"versionName":"1.1","minSdk":31,"size":{len(self.apk_bytes)},'
            f'"sha256":"{self.apk_sha256}"}}\n'
        ).encode("utf-8")
        self.assertEqual((self.out_path / "latest.json").read_bytes(), expected_json)
        self.assertNotIn(SECRET_LIKE_DN, out)
        self.assertIn("GitHub Releases", out)
        self.assertIn("tag v2", out)
        self.assertIn("v2/MizutamaTV.apk", out)
        self.assertIn("latest.json", out)
        self.assertLess(out.index("draft"), out.index("attach"))
        self.assertLess(out.index("attach"), out.index("Latest"))

        prev_path = self.root / "previous-latest.json"
        prev_path.write_bytes(make_previous_json(version_code=9, version_name="1.9"))
        upgrade_out = self.stage_parent / "release-upgrade"
        upgrade_xml = make_xmltree_output(
            version_code=10,
            version_name="1.10.2",
            target_sdk=36,
            update_base_entries=[self._make_update_base_entry(expected_base)],
        )
        upgrade_run, _ = self._make_runner(
            badging_out=make_badging_output(
                version_code="10", version_name="1.10.2", target_sdk="36"
            ),
            xmltree_out=upgrade_xml,
        )
        rc, out, err = self._run_cli(
            fake_run=upgrade_run,
            out=upgrade_out,
            base_url=None,
            github_repo=repo,
            first=False,
            previous=prev_path,
        )
        self.assertEqual(rc, 0, msg=err)
        self.assertEqual(sorted(p.name for p in upgrade_out.iterdir()), ["latest.json", "v10"])
        self.assertIn("tag v10", out)
        self.assertIn("v10/MizutamaTV.apk", out)
        self.assertIn("latest.json", out)
        self.assertLess(out.index("draft"), out.index("attach"))
        self.assertLess(out.index("attach"), out.index("Latest"))

    def test_github_repo_validation_accepts_boundaries_and_preserves_case(self) -> None:
        valid_repos = [
            "a/b",
            "A/B",
            "0/9",
            "Owner-1/Repo_Name.v2-beta",
            "owner/.github",
            "owner/a.git.b",
            "owner/git",
            f"{'a' * 39}/{'b' * 100}",
        ]
        for repo in valid_repos:
            with self.subTest(repo=repo):
                self.assertEqual(stage_release.validate_github_repo(repo), repo)

    def test_github_repo_rejects_invalid_values_without_leaking_input(self) -> None:
        secret_marker = "secret-token-value"
        bad_repos = [
            "",
            "owner",
            "owner/",
            "/repo",
            "owner//repo",
            "owner/repo/",
            "owner/repo/extra",
            "https://github.com/owner/repo",
            "https://github.com/owner/repo/releases/",
            "owner-/repo",
            "own_er/repo",
            "own.er/repo",
            f"{'a' * 40}/repo",
            f"owner/{'b' * 101}",
            "owner/.",
            "owner/..",
            "owner/repo.git",
            "owner/repo.GIT",
            "owner/repo.Git",
            "owner/.git",
            "owner/repo?x=1",
            "owner/repo?",
            "owner/repo#frag",
            "owner/repo#",
            "owner\\repo",
            "owner/re\\po",
            "owner/repo\n",
            "owner/repo\r",
            "owner/repo\t",
            "owner/repo ",
            " owner/repo",
            "owner/re po",
            "owner/repo\x00",
            "owner/repo\x7f",
            "owner/レポ",
            "オーナー/repo",
            "owner/\ud800",
            "owner/repo%20x",
            "owner/repo:1",
            "owner@host/repo",
            f"bad_owner/{secret_marker}?k=1",
        ]
        fake_run, calls = self._make_runner()
        for repo in bad_repos:
            with self.subTest(repo=repr(repo)):
                rc, out, err = self._run_cli(
                    fake_run=fake_run, base_url=None, github_repo=repo
                )
                self.assertEqual(rc, 1)
                self.assertEqual(out, "")
                self.assertTrue(err.startswith("ERROR:"), msg=err)
                self.assertNotIn("Traceback", err)
                self.assertNotIn(secret_marker, err)
                self.assertEqual(calls, [])
                self._assert_no_leftovers()

        with self.assertRaises(stage_release.StageError):
            stage_release.validate_github_repo("-owner/repo")
        out_buf, err_buf = io.StringIO(), io.StringIO()
        with mock.patch("stage_release.subprocess.run", side_effect=fake_run):
            with contextlib.redirect_stdout(out_buf), contextlib.redirect_stderr(err_buf):
                rc = stage_release.main(
                    [
                        "--apk",
                        str(self.apk_path),
                        "--out",
                        str(self.out_path),
                        "--build-tools",
                        str(self.build_tools),
                        "--signer-sha256",
                        EXPECTED_SIGNER,
                        "--github-repo=-owner/repo",
                        "--first",
                    ]
                )
        self.assertEqual(rc, 1)
        self.assertEqual(out_buf.getvalue(), "")
        self.assertTrue(err_buf.getvalue().startswith("ERROR:"), msg=err_buf.getvalue())
        self.assertNotIn("-owner/repo", err_buf.getvalue())
        self.assertEqual(calls, [])
        self._assert_no_leftovers()

    def test_github_repo_manifest_mismatch_and_cross_route_rejection(self) -> None:
        repo = "My-Org/MizutamaTV"
        gh_url = f"https://github.com/{repo}/releases/"
        mismatched_urls = [
            DEFAULT_BASE_URL,
            "https://github.com/my-org/mizutamatv/releases/",
            "https://github.com/Other-Org/MizutamaTV/releases/",
            "https://github.com/My-Org/OtherRepo/releases/",
            "https://github.com/My-Org/MizutamaTV/releases",
            "https://github.com/My-Org/MizutamaTV/releases/latest/",
            "https://github.com/My-Org/MizutamaTV/releases/?x=1",
            "https://github.com/My-Org/MizutamaTV/releases/#f",
            "http://github.com/My-Org/MizutamaTV/releases/",
            "https://GITHUB.COM/My-Org/MizutamaTV/releases/",
        ]
        for bad_url in mismatched_urls:
            with self.subTest(manifest_url=bad_url):
                fake_run, _ = self._make_runner(
                    xmltree_out=make_xmltree_output(
                        update_base_entries=[self._make_update_base_entry(bad_url)]
                    )
                )
                rc, out, err = self._run_cli(
                    fake_run=fake_run, base_url=None, github_repo=repo
                )
                self.assertEqual(rc, 1)
                self.assertEqual(out, "")
                self.assertTrue(err.startswith("ERROR:"), msg=err)
                self._assert_no_leftovers()

        # --base-url must reject a GitHub Releases manifest URL.
        gh_xml = make_xmltree_output(
            update_base_entries=[self._make_update_base_entry(gh_url)]
        )
        fake_run, _ = self._make_runner(xmltree_out=gh_xml)
        rc, _, err = self._run_cli(fake_run=fake_run, base_url=DEFAULT_BASE_URL)
        self.assertEqual(rc, 1)
        self.assertTrue(err.startswith("ERROR:"), msg=err)
        self._assert_no_leftovers()

        # --base-url itself must reject a GitHub Releases URL before running tools.
        pre_run, pre_calls = self._make_runner(xmltree_out=gh_xml)
        rc, _, err = self._run_cli(fake_run=pre_run, base_url=gh_url)
        self.assertEqual(rc, 1)
        self.assertTrue(err.startswith("ERROR:"), msg=err)
        self.assertEqual(pre_calls, [])
        self._assert_no_leftovers()

    def test_github_repo_and_base_url_mutually_exclusive_and_required(self) -> None:
        fake_run, calls = self._make_runner()

        with contextlib.redirect_stderr(io.StringIO()):
            with self.assertRaises(SystemExit) as ctx_none:
                self._run_cli(fake_run=fake_run, base_url=None, github_repo=None)
        self.assertNotEqual(ctx_none.exception.code, 0)

        with contextlib.redirect_stderr(io.StringIO()):
            with self.assertRaises(SystemExit) as ctx_both:
                self._run_cli(
                    fake_run=fake_run,
                    base_url=DEFAULT_BASE_URL,
                    github_repo="My-Org/MizutamaTV",
                )
        self.assertNotEqual(ctx_both.exception.code, 0)

        with self.assertRaises(stage_release.StageError):
            stage_release.stage_release(
                str(self.apk_path),
                str(self.out_path),
                str(self.build_tools),
                EXPECTED_SIGNER,
                None,
                None,
                True,
                github_repo=None,
            )
        with self.assertRaises(stage_release.StageError):
            stage_release.stage_release(
                str(self.apk_path),
                str(self.out_path),
                str(self.build_tools),
                EXPECTED_SIGNER,
                DEFAULT_BASE_URL,
                None,
                True,
                github_repo="My-Org/MizutamaTV",
            )
        self.assertEqual(calls, [])
        self._assert_no_leftovers()

    def test_github_repo_signer_mismatch_hides_cert_info(self) -> None:
        repo = "My-Org/MizutamaTV"
        gh_url = f"https://github.com/{repo}/releases/"
        fake_run, _ = self._make_runner(
            apksigner_out=make_apksigner_output(sha256=OTHER_SIGNER),
            xmltree_out=make_xmltree_output(
                update_base_entries=[self._make_update_base_entry(gh_url)]
            ),
        )
        rc, out, err = self._run_cli(
            fake_run=fake_run, base_url=None, github_repo=repo
        )
        self.assertEqual(rc, 1)
        self.assertEqual(out, "")
        self.assertIn("SHA-256", err)
        self.assertNotIn(SECRET_LIKE_DN, err)
        self.assertNotIn(OTHER_SIGNER, err)
        self.assertNotIn(EXPECTED_SIGNER, err)
        self._assert_no_leftovers()


if __name__ == "__main__":
    unittest.main()
