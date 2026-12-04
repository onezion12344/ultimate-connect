package ai.onezion.phoneclip;

/**
 * Runs one already-validated argv inside Shizuku's UserService process
 * (uid 2000, shell identity). No shell string ever crosses this boundary.
 * Returns a JSON object: {"code":int,"out":"...","err":"..."}.
 */
interface IExec {
    String exec(in String[] argv, int timeoutMs);
}
