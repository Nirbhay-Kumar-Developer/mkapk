#include <iostream>
#include <vector>
#include <string>
#include <algorithm>
#include <filesystem>
#include <cstdio>
#include <exception>
#include <mutex>
#include "mkapk_helpers.hpp"
#include "mkapk_ui.hpp"
#include "mkapk_plugin_manager.hpp"
#include "mkapk_ipc.hpp"
#include "mkapk_config.hpp"

namespace fs = std::filesystem;

void show_help() {
    std::lock_guard<std::mutex> lock(UI::get_console_mutex());
    std::cout << UI::BOLD << "mkapk" << UI::RESET << " - A lightweight Android Build Tool\n"
              << UI::CYAN << "Usage:" << UI::RESET << " mkapk [command] [options]\n\n"
              << UI::CYAN << "Commands:\n" << UI::RESET
              << "  init          Initialize a new project structure from templates.\n"
              << "  build         Build the project (defaults to an incremental Debug build).\n"
              << "  clean         Remove build artifacts.\n"
              << "                  -d  Wipe debug compilation cache (build/debug)\n"
              << "                  -r  Wipe release optimization cache (build/release)\n"
              << "  install <pl>  Unpack and install a signed language plugin package (.pl).\n"
              << "  uninstall <n> Remove a language plugin configuration and its footprint cache.\n"
              << "  help          Show this help menu.\n\n"
              << UI::CYAN << "Options:\n" << UI::RESET
              << "  -release      Build a production-ready package with optimizations and obfuscation.\n"
              << "  -all          Force a complete rebuild from scratch.\n"
              << "  -no-obs       Disable obfuscation when building in release mode.\n"
              << "  -arch <abi>   Target specific architecture (e.g., aarch64, armv7a, x86_64) or 'universal' / 'u'.\n"
              << "  -ndk-all      Generate split architecture APKs along with a universal standalone package.\n"
              << std::endl;
}

bool clean_build_directory(bool target_release, bool target_debug) {
    size_t deleted_count = 0;
    bool all_ok = true;

    // If no flags are passed explicitly, clean both by default
    if (!target_release && !target_debug) {
        target_release = true;
        target_debug = true;
    }

    auto clear_path = [&](const fs::path& target) {
        if (fs::exists(target)) {
            if (fs::is_directory(target)) {
                try {
                    deleted_count += fs::remove_all(target);
                    UI::success("Cleaned: " + target.string());
                } catch (const fs::filesystem_error&) {
                    all_ok = false;
                    UI::error("Failed to clean " + target.string() + ". Please try again or contact the maintainer.");
                }
            } else {
                all_ok = false;
                UI::error("Failed to clean " + target.string() + " (not a directory). Please try again or contact the maintainer.");
            }
        }
    };

    UI::info("Cleaning build directories...");

    if (target_debug) {
        clear_path(fs::absolute("build/debug"));
    }
    if (target_release) {
        clear_path(fs::absolute("build/release"));
    }

    if (all_ok) {
        UI::success("Cleanup complete. Removed " + std::to_string(deleted_count) + " item(s).");
    }
    return all_ok;
}

int main(int argc, char* argv[]) {
    // Disable full block buffering so terminal streams in real time
    std::setvbuf(stdout, nullptr, _IOLBF, 0);
    std::setvbuf(stderr, nullptr, _IONBF, 0);

    std::streambuf* old_cerr_buf = std::cerr.rdbuf();

    std::vector<std::string> args(argv + 1, argv + argc);

    if (args.empty() || args[0] == "help" || args[0] == "--help") {
        show_help();
        std::cerr.rdbuf(old_cerr_buf);
        return 0;
    }
    
    if (args[0] == "-v" || args[0] == "--version") {
        std::cout << "mkapk v0.4.0" << std::endl;
        return 0;
    }

    std::string command = args[0];

    try {
        if (command == "init") {
            bool success = MkapkEnv::init_project();
            std::cerr.rdbuf(old_cerr_buf);
            return success ? 0 : 1;
        }

        if (command == "clean") {
            bool target_release = std::find(args.begin(), args.end(), "-r") != args.end();
            bool target_debug = std::find(args.begin(), args.end(), "-d") != args.end();

            bool success = clean_build_directory(target_release, target_debug);
            std::cerr.rdbuf(old_cerr_buf);
            return success ? 0 : 1;
        }

        if (command == "install") {
            if (args.size() < 2) {
                UI::error("Missing target package path. Usage: mkapk install <plugin.pl>");
                std::cerr.rdbuf(old_cerr_buf);
                return 1;
            }
            bool success = MkapkPluginManager::install_plugin(args[1]);
            std::cerr.rdbuf(old_cerr_buf);
            return success ? 0 : 1;
        }

        if (command == "uninstall") {
            if (args.size() < 2) {
                UI::error("Missing target plugin name. Usage: mkapk uninstall <plugin_name>");
                std::cerr.rdbuf(old_cerr_buf);
                return 1;
            }
            bool success = MkapkPluginManager::uninstall_plugin(args[1]);
            std::cerr.rdbuf(old_cerr_buf);
            return success ? 0 : 1;
        }

        if (command == "build" || (command.size() > 0 && command[0] == '-')) {
            if (command == "build") {
                args.erase(args.begin());
            }

            // LOAD CONFIGURATION STRUCT
            MkapkConfig config = MkapkEnv::load_config();
            if (!config.is_valid) {
                UI::error(UI::Msg::CONFIG_MISSING);
                std::cerr.rdbuf(old_cerr_buf);
                return 1;
            }

            bool is_release = std::find(args.begin(), args.end(), "-release") != args.end();
            bool ndk_all = std::find(args.begin(), args.end(), "-ndk-all") != args.end();

            std::string arch_target = "";
            auto arch_it = std::find(args.begin(), args.end(), "-arch");
            if (arch_it != args.end() && (arch_it + 1) != args.end()) {
                arch_target = *(arch_it + 1);
            }

            // Create context meta details variant layout dynamically
            std::string build_details = is_release ? "Release Mode" : "Debug Mode";
            if (ndk_all) {
                build_details += ", Multi-ABI Output";
            } else if (!arch_target.empty()) {
                build_details += ", ABI: " + arch_target;
            }

            UI::stage(UI::Msg::BUILD_START, build_details);

            // PASS CONFIG STRUCT TO HELPERS
            std::string daemon_classpath = MkapkEnv::get_jni_classpath(config);
            auto daemon_res = IpcClient::start_daemon(daemon_classpath);
            if (daemon_res.is_err()) {
                UI::error("Failed to start JVM daemon.", daemon_res.get_error());
                std::cerr.rdbuf(old_cerr_buf);
                return 1;
            }

            try {
                // PASS CONFIG STRUCT TO BUILD PIPELINE
                std::string result = perform_build(args, config);
                IpcClient::stop_daemon();

                if (result == "up-to-date") {
                    UI::success(UI::Msg::BUILD_UP_TO_DATE, "");
                } else {
                    UI::success(UI::Msg::BUILD_SUCCESS);
                    UI::info("Artifact Location: " + result);
                }
            }
            catch (const std::exception& build_err) {
                IpcClient::stop_daemon();
                UI::error("Build interrupted.", build_err.what());
                std::cerr.rdbuf(old_cerr_buf);
                return 1;
            }
            catch (...) {
                IpcClient::stop_daemon();
                UI::error(UI::Msg::FATAL_INTERNAL);
                std::cerr.rdbuf(old_cerr_buf);
                return 1;
            }
        }
        else {
            UI::error("Unknown command: '" + command + "'. Use 'mkapk help' to get a list of supported commands.");
            std::cerr.rdbuf(old_cerr_buf);
            return 1;
        }
    }
    catch (const std::exception& e) {
        UI::error("Fatal Error", e.what());
        std::cerr.rdbuf(old_cerr_buf);
        return 1;
    }

    std::cerr.rdbuf(old_cerr_buf);
    return 0;
}
