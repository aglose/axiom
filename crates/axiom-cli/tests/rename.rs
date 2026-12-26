use std::{fs, process::Command};

#[test]
fn both_names_work_in_an_installed_bundle() {
    let root = std::env::temp_dir().join(format!("axiomatic-install-{}", std::process::id()));
    fs::create_dir_all(root.join("libexec")).unwrap();
    fs::write(root.join("libexec/axiom-agent-all.jar"), "").unwrap();
    fs::create_dir_all(root.join("bin")).unwrap();
    let binary = root.join("bin/axiom");
    fs::copy(env!("CARGO_BIN_EXE_axiomatic"), &binary).unwrap();
    fs::hard_link(&binary, root.join("bin/axiomatic")).unwrap();
    let baseline = root.join("baseline.axg");
    let current = root.join("current.axg");
    fs::write(&baseline, "#AXIOM-GOLDEN-V4 2 2\nA\tM:a\t1\nA\tM:b\t2\nT\tRateTest#a\t1\t1\t1\tM:a\nT\tRateTest#b\t1\t1\t1\tM:b\n").unwrap();
    fs::write(&current, "#AXIOM-GOLDEN-V4 2 0\nA\tM:a\t3\nA\tM:b\t2\n").unwrap();
    for name in ["axiomatic", "axiom"] {
        let run = |args: &[&str]| {
            let output = Command::new(root.join("bin").join(name))
                .env_remove("AXIOM_HOME")
                .args(args)
                .output()
                .unwrap();
            assert!(output.status.success(), "{output:?}");
            String::from_utf8(output.stdout).unwrap()
        };
        assert_eq!(
            run(&["--version"]),
            format!("{name} {}\n", env!("CARGO_PKG_VERSION"))
        );
        assert!(run(&["--help"]).contains(&format!("  {name} select ")));
        let selected = run(&[
            "select",
            "--golden",
            baseline.to_str().unwrap(),
            "--current",
            current.to_str().unwrap(),
        ]);
        assert_eq!(
            selected.lines().skip(1).collect::<Vec<_>>(),
            ["  -> RUN RateTest#a"]
        );
        let share = root.join("share").join(name);
        fs::create_dir_all(&share).unwrap();
        let script = share.join("axiom-shadow.init.gradle.kts");
        fs::write(&script, "").unwrap();
        assert_eq!(
            run(&["path", "shadow-init"]).trim(),
            script.canonicalize().unwrap().to_str().unwrap()
        );
        fs::remove_file(script).unwrap();
    }
    fs::remove_dir_all(root).unwrap();
}
