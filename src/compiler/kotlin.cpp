#include <vector>
#include <string>
#include <filesystem>
#include <fstream>
#include <set>
#include <cstdlib>

#include "mkapk_ui.hpp"
#include "mkapk_result.hpp"
#include "mkapk_tools.hpp"

namespace fs = std::filesystem;

Result<void> compile_incremental_kotlin(
    const std::string& KOTLINC,
    const fs::path& android_jar,
    const fs::path& classes_dir,
    const std::vector<fs::path>& changed_files,
    RunFunc run_func,
    const std::vector<fs::path>& compose_plugin_jars,
    bool is_release,
    const std::vector<std::string>& classpath_extra,
    const std::vector<std::string>& extra_flags)
{
    if (changed_files.empty()) return Result<void>::success();

    UI::stage(UI::Msg::STAGE_KOTLIN, "Compiling " + std::to_string(changed_files.size()) + " files");

    fs::create_directories(classes_dir);

    // Track paths to deduplicate while maintaining resolution priority
    std::vector<std::string> cp_components;
    std::set<std::string> visited_paths;

    auto add_to_cp = [&](const fs::path& p) {
        if (fs::exists(p)) {
            std::string abs_str = fs::absolute(p).string();
            if (visited_paths.find(abs_str) == visited_paths.end()) {
                visited_paths.insert(abs_str);
                cp_components.push_back(abs_str);
            }
        }
    };

    // 1. Android SDK Bootclasspath
    add_to_cp(android_jar);

    // 2. Active Output Directory (for joint compilation with generated R.java & Java class references)
    add_to_cp(classes_dir);

    // 3. Local Project Libs Directory (.jar dependencies)
    fs::path libs_dir = "libs";
    if (fs::exists(libs_dir)) {
        for (const auto& entry : fs::recursive_directory_iterator(libs_dir)) {
            if (entry.is_regular_file() && entry.path().extension() == ".jar") {
                add_to_cp(entry.path());
            }
        }
    }

    // 4. Resolved Maven AAR/JAR Extracted Classpaths (Crucial for androidx/lifecycleScope/etc.)
    for (const auto& extra : classpath_extra) {
        if (!extra.empty()) {
            add_to_cp(fs::path(extra));
        }
    }

    // Assemble the delimited classpath string
    std::string classpath = "";
    for (size_t i = 0; i < cp_components.size(); ++i) {
        classpath += cp_components[i] + (i == cp_components.size() - 1 ? "" : ":");
    }

    // 5. Base Compiler Flags (Targeting JVM 17 for modern runtime compatibility)
    std::vector<std::string> args = {
        KOTLINC,
        "-jvm-target", "17",
        "-no-jdk",
        "-classpath", classpath,
        "-d", fs::absolute(classes_dir).string()
    };

    // 6. Automated Release Bytecode Stripping
    // Drops runtime parameter null-checks (checkNotNullParameter), cutting code size
    if (is_release) {
        args.push_back("-Xno-param-assertions");
        args.push_back("-Xno-call-assertions");
        args.push_back("-nowarn");
    }

    // 7. Jetpack Compose Compiler Plugin Integration
    if (!compose_plugin_jars.empty()) {
        std::string plugin_cp;
        bool is_legacy_androidx_compiler = false;
        for (const auto& jar : compose_plugin_jars) {
            if (fs::exists(jar)) {
                std::string abs_jar = fs::absolute(jar).string();
                if (abs_jar.find("androidx/compose/compiler") != std::string::npos ||
                    abs_jar.find("androidx.compose.compiler") != std::string::npos) {
                    is_legacy_androidx_compiler = true;
                }
                if (!plugin_cp.empty()) plugin_cp += ",";
                plugin_cp += abs_jar;
            }
        }
        if (!plugin_cp.empty()) {
            args.push_back("-Xplugin=" + plugin_cp);
            if (is_legacy_androidx_compiler) {
                args.push_back("-P");
                args.push_back("plugin:androidx.compose.compiler.plugins.kotlin:suppressKotlinVersionCompatibilityCheck=true");
            }
        }
    }

    // 8. Auto-Detect and Enable Standard Kotlin Compiler Plugins (Parcelize & Serialization)
    const char* prefix_env = std::getenv("PREFIX");
    fs::path kotlin_lib_root = prefix_env ? fs::path(prefix_env) / "opt/kotlin/lib/" : "/data/data/com.termux/files/usr/opt/kotlin/lib/";

    fs::path parcelize_plugin = kotlin_lib_root / "kotlin-parcelize-compiler.jar";
    fs::path serialization_plugin = kotlin_lib_root / "kotlinx-serialization-compiler.jar";

    // Fallback: query KOTLIN_HOME for plugin paths
    if (!fs::exists(parcelize_plugin) || !fs::exists(serialization_plugin)) {
        const char* kotlin_home = std::getenv("KOTLIN_HOME");
        if (kotlin_home) {
            fs::path kh = kotlin_home;
            if (!fs::exists(parcelize_plugin)) {
                fs::path cand = kh / "lib" / "kotlin-parcelize-compiler.jar";
                if (fs::exists(cand)) parcelize_plugin = cand;
            }
            if (!fs::exists(serialization_plugin)) {
                fs::path cand = kh / "lib" / "kotlinx-serialization-compiler.jar";
                if (fs::exists(cand)) serialization_plugin = cand;
            }
        }
    }

    if (fs::exists(parcelize_plugin)) {
        args.push_back("-Xplugin=" + fs::absolute(parcelize_plugin).string());
    }

    if (fs::exists(serialization_plugin)) {
        args.push_back("-Xplugin=" + fs::absolute(serialization_plugin).string());
    }

    if (!extra_flags.empty()) {
        args.insert(args.end(), extra_flags.begin(), extra_flags.end());
    }

    // 9. Write source file paths to an arg-file (@kotlin_sources.txt) to avoid OS ARG_MAX limits
    fs::path sources_list_file = classes_dir / "kotlin_sources.txt";
    std::ofstream f(sources_list_file);
    if (f.is_open()) {
        for (const auto& p : changed_files) {
            f << fs::absolute(p).string() << "\n";
        }
        f.close();
        args.push_back("@" + sources_list_file.string());
    } else {
        return Result<void>::error("Could not write intermediate compilation argument routing maps to: " + sources_list_file.string());
    }

    auto res = run_func(args, "Kotlin compilation (kotlinc) failed");
    if (res.is_err()) return res;

    return Result<void>::success();
}
