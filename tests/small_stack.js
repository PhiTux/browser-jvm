// Loaded before a Node program: gives its workers a stack about as large as
// Chromium does, 500 KB instead of 4 MB.
"use strict";

const threads = require("worker_threads");

threads.Worker = class extends threads.Worker {
  constructor(file, options) {
    // Node keeps 192 KB of it for itself.
    super(file, { ...options, resourceLimits: { ...options?.resourceLimits, stackSizeMb: 0.68 } });
  }
};
