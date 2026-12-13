package io.github.henryklayvin.morph.application;

import io.github.henryklayvin.morph.engine.IsolatedWorker;
import java.io.OutputStream;
import java.io.PrintStream;
import java.util.ArrayList;

/**
 * Entry point of the child processes that run conversions (docs/adr/0015). Started by the engine, never by people;
 * serves one conversion and ends.
 */
public final class WorkerMain {

    private WorkerMain() {
    }

    public static void main(String[] args) {
        // What a library prints could quote the document (docs/adr/0011); the engine discards it anyway.
        PrintStream nowhere = new PrintStream(OutputStream.nullOutputStream());
        System.setOut(nowhere);
        System.setErr(nowhere);
        System.exit(IsolatedWorker.serve(MorphRuntime.loadProviders(new ArrayList<>()), System.in));
    }
}
