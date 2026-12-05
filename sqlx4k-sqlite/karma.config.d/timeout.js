// The browser (wasmJs) tests: some wait on purpose (acquire timeouts, ...), longer than mocha's default of 2 seconds.
config.set({
    client: {
        mocha: {
            timeout: 60000
        }
    }
});
