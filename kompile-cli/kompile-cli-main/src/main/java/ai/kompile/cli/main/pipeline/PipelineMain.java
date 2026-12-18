package ai.kompile.cli.main.pipeline;

import ai.kompile.cli.main.extensions.InstalledCliExtensions;
import picocli.CommandLine;

import java.util.concurrent.Callable;

@CommandLine.Command(name = "pipeline",
        subcommands = {
                PipelineValidate.class,
                PipelineListSteps.class,
                PipelineBatch.class
        },
        modelTransformer = PipelineMain.OptionalNewStepTransformer.class,
        mixinStandardHelpOptions = false,
        description = "Validate pipeline definitions and inspect authoring schemas.\n" +
                "Use the stdio MCP 'pipeline' tool to create, version, run, cancel, promote, " +
                "and roll back managed pipelines.")
public class PipelineMain implements Callable<Integer> {

    @Override
    public Integer call() throws Exception {
        CommandLine commandLine = new CommandLine(new PipelineMain());
        commandLine.usage(System.err);
        return 0;
    }

    /**
     * Attaches {@code new-step} when {@code kompile-local-runtime} is installed; otherwise
     * registers an actionable stub so Picocli reflection stays model-free in slim CLI harnesses.
     */
    public static final class OptionalNewStepTransformer implements CommandLine.IModelTransformer {
        @Override
        public CommandLine.Model.CommandSpec transform(CommandLine.Model.CommandSpec commandSpec) {
            if (commandSpec.subcommands().containsKey("new-step")) {
                return commandSpec;
            }
            if (InstalledCliExtensions.isLocalRuntimePresent()) {
                try {
                    Class<?> cls = Class.forName("ai.kompile.cli.main.exec.NewStepCreator");
                    Object instance = cls.getDeclaredConstructor().newInstance();
                    commandSpec.addSubcommand("new-step", new CommandLine(instance));
                    return commandSpec;
                } catch (Throwable ignored) {
                    // Fall through to unavailable stub below.
                }
            }
            commandSpec.addSubcommand("new-step", new CommandLine(new UnavailableNewStepCommand()));
            return commandSpec;
        }
    }

    @CommandLine.Command(name = "new-step", mixinStandardHelpOptions = true,
            description = "Author a pipeline step (requires kompile-local-runtime).")
    static final class UnavailableNewStepCommand implements Callable<Integer> {
        @Override
        public Integer call() {
            System.err.println("Pipeline step authoring requires kompile-local-runtime. "
                    + "Install it with: kompile install local-runtime");
            return 1;
        }
    }
}
