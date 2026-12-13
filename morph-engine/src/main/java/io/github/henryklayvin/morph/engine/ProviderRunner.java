package io.github.henryklayvin.morph.engine;

import io.github.henryklayvin.morph.contracts.ConversionPlan;
import io.github.henryklayvin.morph.contracts.ConversionProvider;
import io.github.henryklayvin.morph.contracts.MorphException;
import io.github.henryklayvin.morph.contracts.ProducedOutput;
import java.util.List;

/** Runs the execution stage of a conversion: in this process, or in a child process. */
interface ProviderRunner {

    /**
     * @return the outputs, inside the work directory of {@code context}; their checks have not run yet when this
     *         process ran the provider, and already ran where a child process did
     */
    List<ProducedOutput> run(ConversionProvider provider, ConversionPlan plan, JobContext context)
            throws MorphException;

    static ProviderRunner of(Isolation isolation) {
        return isolation.enabled() ? new ChildProcessRunner(isolation) : (provider, plan, context) ->
                ConversionPipeline.convert(provider, context);
    }
}
