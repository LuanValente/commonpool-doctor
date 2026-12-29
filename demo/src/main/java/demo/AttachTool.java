package demo;

import com.sun.tools.attach.VirtualMachine;

/**
 * Ferramenta de teste do M0: anexa o agente a outra JVM (agentmain -> mode=MAP).
 */
public final class AttachTool {
    private AttachTool() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("usage: AttachTool <pid> <agent-jar> [agent-args]");
            System.exit(2);
        }
        VirtualMachine vm = VirtualMachine.attach(args[0]);
        try {
            vm.loadAgent(args[1], args.length > 2 ? args[2] : "");
            System.out.println("attached pid=" + args[0] + " agent=" + args[1]);
        } finally {
            vm.detach();
        }
    }
}
