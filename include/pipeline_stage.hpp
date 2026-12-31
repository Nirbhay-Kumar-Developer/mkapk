#ifndef MKAPK_PIPELINE_STAGE_HPP
#define MKAPK_PIPELINE_STAGE_HPP

#include <vector>
#include <string>
#include <map>
#include <filesystem>
#include "mkapk_config.hpp"
#include "mkapk_tools.hpp"
#include "mkapk_result.hpp"

struct PipelineContext {
    std::vector<std::string> raw_args;
    bool is_release = false;
    bool force_all = false;
    bool ndk_all = false;
    std::string arch_target;

    std::filesystem::path bin_dir;
    std::filesystem::path build_dir;
    std::filesystem::path src_dir;
    std::filesystem::path res_dir;
    std::filesystem::path manifest_path;
    std::filesystem::path android_jar;

    std::map<std::string, std::string> tools;
    RunFunc run_func;

    std::vector<std::string> all_resolved_artifacts;
    std::vector<std::filesystem::path> compose_plugin_jars;
    std::vector<std::filesystem::path> annotation_processor_jars;
    std::filesystem::path active_manifest_path;
    BuildResults diff;
    std::map<std::string, std::string> new_state;
    bool resources_triggered = false;
    std::vector<std::string> compile_architectures;

    std::string final_output_msg;
};

class PipelineStage {
public:
    virtual ~PipelineStage() = default;
    virtual Result<void> execute(const MkapkConfig& config, PipelineContext& ctx) = 0;
};

// FIX: Declare concrete pipeline stage implementations
class DependencyStage : public PipelineStage {
public:
    Result<void> execute(const MkapkConfig& config, PipelineContext& ctx) override;
};

class ResourceStage : public PipelineStage {
public:
    Result<void> execute(const MkapkConfig& config, PipelineContext& ctx) override;
};

class NativeStage : public PipelineStage {
public:
    // Virtual interface override
    Result<void> execute(const MkapkConfig& config, PipelineContext& ctx) override;

    // Decoupled overload for thread-safe asynchronous execution (no references to PipelineContext or ctx.diff)
    Result<void> execute(
        const MkapkConfig& config,
        const std::filesystem::path& src_dir,
        const std::filesystem::path& build_dir,
        const std::vector<std::string>& compile_architectures,
        RunFunc run_func,
        std::vector<std::filesystem::path> changed_files,
        bool mode_switched,
        bool config_changed,
        bool force_all
    );
};

class JvmStage : public PipelineStage {
public:
    Result<void> execute(const MkapkConfig& config, PipelineContext& ctx) override;
};

class PackageStage : public PipelineStage {
public:
    Result<void> execute(const MkapkConfig& config, PipelineContext& ctx) override;
};

#endif // MKAPK_PIPELINE_STAGE_HPP
