#define _POSIX_C_SOURCE 200112L
#include <spawn.h>
#include <unistd.h>
#include <sys/wait.h>
#include <vector>
#include <string>
#include <algorithm>
#include <filesystem>
#include <sstream>
#include <cstdlib>

#include "mkapk_helpers.hpp"
#include "mkapk_ipc.hpp"
#include "mkapk_result.hpp"

extern char** environ;
namespace fs = std::filesystem;

/**
 * Smart Command Runner: Routes tools to either the persistent Daemon or native posix_spawn.
 */
Result<void> smart_run(const std::vector<std::string>& args, const std::string& err_msg) {
    if (args.empty()) {
        return Result<void>::success();
    }

    std::string tool_path = args[0];
    size_t last_slash = tool_path.find_last_of('/');
    std::string tool_name = (last_slash == std::string::npos) ? tool_path : tool_path.substr(last_slash + 1);

    // [ANTI-FREEZE PATCH]: Bypass the isolated Java Daemon for apksigner on Release builds.
    // This allows the native child process to cleanly inherit the parent's terminal
    // stdin context so you can type your password securely.
    bool is_release_signing = (tool_name == "apksigner" &&
                               std::find(args.begin(), args.end(), "androiddebugkey") == args.end());

    bool use_daemon = (tool_name == "d8" || tool_name == "r8" ||
                       tool_name == "javac" || tool_name == "resguard" ||
                       (tool_name == "apksigner" && !is_release_signing) ||
                       tool_name == "kotlinc");

    if (use_daemon) {
        std::vector<std::string> daemon_args = args;
        daemon_args[0] = tool_name;

        // Return the IPC execution result so failures are propagated up the pipeline
        return IpcClient::call_java_tool(daemon_args);
    } else {
        // Resolve tool via PATH if not absolute
        std::string resolved_tool = tool_path;
        if (tool_path.find('/') == std::string::npos) {
            const char* path_env = std::getenv("PATH");
            if (path_env) {
                std::stringstream ss(path_env);
                std::string dir;
                while (std::getline(ss, dir, ':')) {
                    fs::path candidate = fs::path(dir) / tool_path;
                    if (fs::exists(candidate)) {
                        resolved_tool = candidate.string();
                        break;
                    }
                }
            }
        }

        // For interactive release signing, inherit stdio directly so password prompts remain visible.
        if (is_release_signing) {
            bool success = MkapkEnv::run_system_cmd(args);
            if (!success) {
                return Result<void>::error("External tool failed: " + tool_name + "\n" + err_msg);
            }
            return Result<void>::success();
        }

        // Capture stderr for rich error reporting
        int err_pipe[2];
        if (pipe(err_pipe) == -1) {
            bool success = MkapkEnv::run_system_cmd(args);
            if (!success) {
                return Result<void>::error("External tool failed: " + tool_name + "\n" + err_msg);
            }
            return Result<void>::success();
        }

        posix_spawn_file_actions_t actions;
        posix_spawn_file_actions_init(&actions);
        posix_spawn_file_actions_adddup2(&actions, err_pipe[1], STDERR_FILENO);
        posix_spawn_file_actions_addclose(&actions, err_pipe[0]);
        posix_spawn_file_actions_addclose(&actions, err_pipe[1]);

        std::vector<char*> c_args;
        c_args.reserve(args.size() + 1);
        c_args.push_back(const_cast<char*>(resolved_tool.c_str()));
        for (size_t i = 1; i < args.size(); ++i) {
            c_args.push_back(const_cast<char*>(args[i].c_str()));
        }
        c_args.push_back(nullptr);

        pid_t pid;
        int spawn_status = posix_spawnp(&pid, c_args[0], &actions, nullptr, c_args.data(), environ);
        posix_spawn_file_actions_destroy(&actions);
        close(err_pipe[1]);

        if (spawn_status != 0) {
            close(err_pipe[0]);
            return Result<void>::error("Failed to spawn tool: " + tool_name + "\n" + err_msg);
        }

        std::string stderr_output;
        char buf[4096];
        ssize_t n;
        while ((n = read(err_pipe[0], buf, sizeof(buf))) > 0) {
            stderr_output.append(buf, n);
        }
        close(err_pipe[0]);

        int status;
        bool success = false;
        if (waitpid(pid, &status, 0) != -1) {
            success = (WIFEXITED(status) && WEXITSTATUS(status) == 0);
        }

        if (!success) {
            std::string detail = stderr_output.empty()
                ? err_msg
                : (err_msg + "\n--- Tool stderr ---\n" + stderr_output);
            return Result<void>::error("External tool failed: " + tool_name + "\n" + detail);
        }

        return Result<void>::success();
    }
}
