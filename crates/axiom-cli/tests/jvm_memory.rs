#![cfg(unix)]

use std::{env, fs, os::unix::fs::PermissionsExt, process::Command};

/// A large capture does not fit in the JVM's default heap, a quarter of the memory.
#[test]
fn commands_that_load_a_whole_capture_may_use_most_of_the_memory() {
    let home = env::temp_dir().join(format!("axiom-jvm-memory-{}", std::process::id()));
    let jar = home.join("jvm/axiom-agent/build/libs/axiom-agent-all.jar");
    fs::create_dir_all(jar.parent().unwrap()).unwrap();
    fs::write(&jar, "").unwrap();
    let java = home.join("java");
    fs::write(&java, "#!/bin/sh\nprintf '%s\\n' \"$@\"\n").unwrap();
    fs::set_permissions(&java, fs::Permissions::from_mode(0o755)).unwrap();

    let raised = |command: &str| {
        let output = Command::new(env!("CARGO_BIN_EXE_axiom"))
            .arg(command)
            .env("AXIOM_HOME", &home)
            .env("PATH", format!("{}:/usr/bin:/bin", home.display()))
            .output()
            .unwrap();
        let args = String::from_utf8(output.stdout).unwrap();
        assert!(args.lines().any(|a| a == command), "{command} did not start java: {args}");
        args.lines().any(|a| a == "-XX:MaxRAMPercentage=75")
    };
    for command in ["snapshot", "pack", "promote", "apksim-promote", "verify", "audit"] {
        assert!(raised(command), "{command}");
    }
    assert!(!raised("run"), "the runner leaves the memory to its workers");
    fs::remove_dir_all(home).unwrap();
}
