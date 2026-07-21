// dashboard adds react and ts rules later
export default [
  { ignores: ["**/dist/"] },
  {
    files: ["**/*.js", "**/*.mjs"],
    rules: {
      "no-unused-vars": "error",
      "no-undef": "off",
    },
  },
];
