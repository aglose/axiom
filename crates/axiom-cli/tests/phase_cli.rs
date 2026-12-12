//! `axiom phase` as a CI step uses it: the real binary around a real command.
#![cfg(unix)]

use std::env;
use std::fs;
use std::path::PathBuf;
use std::process::Command;

fn axiom() -> Command {
    Command::new(env!("CARGO_BIN_EXE_axiom"))
}

fn temp_dir(name: &str) -> PathBuf {
    let dir = env::temp_dir().join(format!("axiom-phase-cli-{name}-{}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    dir
}

#[test]
fn the_command_runs_unchanged_and_its_cost_is_appended_to_the_log() {
    let dir = temp_dir("rows");
    let log = dir.join("nested/phases.tsv");

    let ok = axiom()
        .args(["phase", "--name", "first step", "--log"])
        .arg(&log)
        .args(["--", "sh", "-c", "echo to-stdout; echo to-stderr >&2"])
        .output()
        .unwrap();
    assert_eq!(Some(0), ok.status.code());
    assert_eq!("to-stdout\n", String::from_utf8_lossy(&ok.stdout), "stdout is the command's alone");
    let err = String::from_utf8_lossy(&ok.stderr);
    assert!(err.contains("to-stderr") && err.contains("[axiom] phase first step: "), "{err}");

    // The exit code is the command's, also when it fails
    let failed = axiom()
        .args(["phase", "--name", "fails", "--log"])
        .arg(&log)
        .args(["--", "sh", "-c", "exit 7"])
        .output()
        .unwrap();
    assert_eq!(Some(7), failed.status.code());
    // A command ended by a signal exits the way a shell reports it
    let killed = axiom()
        .args(["phase", "--name", "killed", "--log"])
        .arg(&log)
        .args(["--", "sh", "-c", "kill -TERM $$"])
        .output()
        .unwrap();
    assert_eq!(Some(143), killed.status.code());

    let text = fs::read_to_string(&log).unwrap();
    let lines: Vec<&str> = text.lines().collect();
    assert_eq!(4, lines.len(), "{text}");
    assert_eq!("#axiom-phases 1", lines[0]);
    assert!(lines[1].starts_with("phase=first step\t") && lines[1].contains("\texit=0\t"), "{text}");
    assert!(lines[2].starts_with("phase=fails\t") && lines[2].contains("\texit=7\t"), "{text}");
    assert!(lines[3].contains("\texit=143\t"), "{text}");
    for line in &lines[1..] {
        for key in ["wallMs=", "samples=", "rssPeak=", "rssEnd=", "cmd=sh -c "] {
            assert!(line.contains(&format!("\t{key}")), "{key} in {line}");
        }
    }

    let report = axiom().args(["phase", "report", "--log"]).arg(&log).output().unwrap();
    assert_eq!(Some(0), report.status.code());
    let table = String::from_utf8_lossy(&report.stdout);
    assert!(table.contains("first step") && table.contains("fails") && table.contains("total"), "{table}");
    let markdown = axiom().args(["phase", "report", "--format", "markdown", "--log"]).arg(&log).output().unwrap();
    assert!(String::from_utf8_lossy(&markdown.stdout).starts_with("### Axiom phases\n"));
    let _ = fs::remove_dir_all(&dir);
}

#[test]
fn a_command_that_cannot_start_and_a_missing_log_are_errors() {
    let dir = temp_dir("errors");
    let log = dir.join("phases.tsv");
    let missing = axiom()
        .args(["phase", "--name", "x", "--log"])
        .arg(&log)
        .args(["--", "/no/such/command"])
        .output()
        .unwrap();
    assert_eq!(Some(127), missing.status.code());
    assert!(!log.exists(), "nothing ran, so nothing is recorded");

    let usage = axiom().args(["phase", "--log"]).arg(&log).args(["--", "true"]).output().unwrap();
    assert_eq!(Some(1), usage.status.code());
    assert!(String::from_utf8_lossy(&usage.stderr).contains("--name is required"));

    let report = axiom().args(["phase", "report", "--log"]).arg(&log).output().unwrap();
    assert_eq!(Some(1), report.status.code());
    let _ = fs::remove_dir_all(&dir);
}
