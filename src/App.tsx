import React, { useState } from 'react';
import { 
  Building2, ShieldCheck, Terminal, Cpu, CheckCircle2, 
  Download, FileText, Layers, Sparkles, BookOpen, Activity, Award
} from 'lucide-react';

export default function App() {
  const [activeTab, setActiveTab] = useState<'overview' | 'ledger' | 'architecture' | 'docs'>('overview');

  return (
    <div className="min-h-screen bg-slate-950 text-slate-100 flex flex-col font-sans antialiased selection:bg-indigo-500 selection:text-white">
      {/* Top Header */}
      <header className="border-b border-slate-800 bg-slate-900/80 backdrop-blur sticky top-0 z-50">
        <div className="max-w-7xl mx-auto px-4 sm:px-6 lg:px-8 h-16 flex items-center justify-between">
          <div className="flex items-center space-x-3">
            <div className="p-2 bg-indigo-600 rounded-xl shadow-lg shadow-indigo-500/30">
              <Building2 className="w-6 h-6 text-white" />
            </div>
            <div>
              <h1 className="text-lg font-bold bg-gradient-to-r from-indigo-400 via-sky-300 to-emerald-400 bg-clip-text text-transparent">
                AI Company v5
              </h1>
              <p className="text-xs text-slate-400">Autonomous Multi-Department Android Enterprise Agent System</p>
            </div>
          </div>

          <div className="flex items-center space-x-3">
            <a
              href="/app-release.apk"
              download
              className="flex items-center space-x-2 px-4 py-2 bg-indigo-600 hover:bg-indigo-500 text-white text-sm font-medium rounded-xl shadow-md transition-all transform hover:scale-[1.02] active:scale-[0.98]"
            >
              <Download className="w-4 h-4" />
              <span>Download APK</span>
            </a>
          </div>
        </div>
      </header>

      {/* Navigation Tabs */}
      <nav className="bg-slate-900/50 border-b border-slate-800">
        <div className="max-w-7xl mx-auto px-4 sm:px-6 lg:px-8 flex space-x-6 overflow-x-auto">
          {[
            { id: 'overview', label: 'Overview & Features', icon: Sparkles },
            { id: 'ledger', label: 'Compliance Ledger', icon: ShieldCheck },
            { id: 'architecture', label: 'Architecture & Tools', icon: Layers },
            { id: 'docs', label: 'Documentation & Guides', icon: BookOpen },
          ].map((tab) => {
            const Icon = tab.icon;
            const active = activeTab === tab.id;
            return (
              <button
                key={tab.id}
                onClick={() => setActiveTab(tab.id as any)}
                className={`flex items-center space-x-2 py-4 px-3 border-b-2 font-medium text-sm transition-colors whitespace-nowrap ${
                  active
                    ? 'border-indigo-500 text-indigo-400'
                    : 'border-transparent text-slate-400 hover:text-slate-200 hover:border-slate-700'
                }`}
              >
                <Icon className="w-4 h-4" />
                <span>{tab.label}</span>
              </button>
            );
          })}
        </div>
      </nav>

      {/* Main Body */}
      <main className="flex-1 max-w-7xl w-full mx-auto px-4 sm:px-6 lg:px-8 py-8">
        {activeTab === 'overview' && (
          <div className="space-y-10">
            {/* Hero Banner */}
            <div className="relative overflow-hidden rounded-3xl bg-gradient-to-br from-indigo-950 via-slate-900 to-slate-950 border border-indigo-500/20 p-8 sm:p-12 shadow-2xl">
              <div className="absolute top-0 right-0 -mt-12 -mr-12 w-96 h-96 bg-indigo-500/10 rounded-full blur-3xl pointer-events-none" />
              <div className="relative z-10 max-w-3xl space-y-6">
                <div className="inline-flex items-center space-x-2 px-3 py-1 rounded-full bg-indigo-500/10 border border-indigo-500/25 text-indigo-300 text-xs font-semibold">
                  <Activity className="w-3.5 h-3.5 animate-pulse" />
                  <span>Full Parity Enforced • Hermes v5 Engine</span>
                </div>
                <h2 className="text-3xl sm:text-5xl font-extrabold tracking-tight text-white">
                  Autonomous Enterprise AI in Your Pocket
                </h2>
                <p className="text-slate-300 text-base sm:text-lg leading-relaxed">
                  AI Company v5 is a native Android Kotlin &amp; Jetpack Compose enterprise app featuring 8 fully structured departments, 20+ specialized AI agents, Termux and Docker/Modal execution backends, Model Context Protocol (MCP) clients, and rigorous verification hooks.
                </p>
                <div className="flex flex-wrap gap-4 pt-2">
                  <a
                    href="/app-release.apk"
                    download
                    className="flex items-center space-x-2 px-6 py-3 bg-gradient-to-r from-indigo-600 to-violet-600 hover:from-indigo-500 hover:to-violet-500 text-white font-semibold rounded-2xl shadow-xl shadow-indigo-600/35 transition-all transform hover:scale-105"
                  >
                    <Download className="w-5 h-5" />
                    <span>Get APK (v2.0.0)</span>
                  </a>
                  <button
                    onClick={() => setActiveTab('ledger')}
                    className="flex items-center space-x-2 px-6 py-3 bg-slate-800 hover:bg-slate-700 text-slate-200 font-semibold rounded-2xl border border-slate-700 transition-all"
                  >
                    <ShieldCheck className="w-5 h-5 text-emerald-400" />
                    <span>View Compliance Ledger</span>
                  </button>
                </div>
              </div>
            </div>

            {/* Feature Grid */}
            <div className="grid grid-cols-1 md:grid-cols-3 gap-6">
              {[
                {
                  title: "Multi-Department AI",
                  desc: "CEO, COO, PMO, CTO, Engineering, Research, Finance, Legal, and Creative departments collaborating via DAG task graphs.",
                  icon: Building2,
                  color: "text-indigo-400 bg-indigo-500/10 border-indigo-500/20"
                },
                {
                  title: "Hermes Brain & Skills",
                  desc: "Reusable SKILL.md playbooks, curated persistent memory, FTS4 session search, and autonomous task-to-skill distillation.",
                  icon: Cpu,
                  color: "text-emerald-400 bg-emerald-500/10 border-emerald-500/20"
                },
                {
                  title: "Execution & Safety",
                  desc: "Termux HTTP sidecar, Docker API, Modal/Daytona remote backends, Tiered SafetyPolicy, and HookEngine completion gates.",
                  icon: Terminal,
                  color: "text-violet-400 bg-violet-500/10 border-violet-500/20"
                }
              ].map((feat, idx) => {
                const Icon = feat.icon;
                return (
                  <div key={idx} className={`p-6 rounded-2xl border bg-slate-900/60 backdrop-blur space-y-4 shadow-lg ${feat.color}`}>
                    <div className={`w-12 h-12 rounded-xl flex items-center justify-center border ${feat.color}`}>
                      <Icon className="w-6 h-6" />
                    </div>
                    <h3 className="text-xl font-bold text-white">{feat.title}</h3>
                    <p className="text-slate-400 text-sm leading-relaxed">{feat.desc}</p>
                  </div>
                );
              })}
            </div>

            {/* Quick Specs */}
            <div className="rounded-2xl bg-slate-900 border border-slate-800 p-8 space-y-6">
              <h3 className="text-xl font-bold text-white flex items-center space-x-2">
                <Award className="w-5 h-5 text-indigo-400" />
                <span>Technical Highlights &amp; Specifications</span>
              </h3>
              <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-4 gap-6">
                {[
                  { label: "App Framework", val: "Jetpack Compose & Material 3" },
                  { label: "Database", val: "Room DB (Migrations 1→5)" },
                  { label: "Key Storage", val: "Encrypted DataStore (AES-GCM)" },
                  { label: "Tool Parity", val: "39 Capabilities (T01–T39)" }
                ].map((spec, i) => (
                  <div key={i} className="p-4 rounded-xl bg-slate-950/60 border border-slate-800">
                    <span className="text-xs font-semibold text-slate-500 uppercase tracking-wider">{spec.label}</span>
                    <p className="text-slate-200 font-medium mt-1">{spec.val}</p>
                  </div>
                ))}
              </div>
            </div>
          </div>
        )}

        {activeTab === 'ledger' && (
          <div className="space-y-6">
            <div className="flex items-center justify-between">
              <div>
                <h3 className="text-2xl font-bold text-white">Compliance Ledger</h3>
                <p className="text-sm text-slate-400">Tracking all verified problems (P1–P20), capabilities (T01–T39), and rules (R01–R12).</p>
              </div>
              <div className="px-3 py-1 bg-emerald-500/10 border border-emerald-500/25 rounded-full text-emerald-400 text-xs font-semibold">
                100% Fully Verified &amp; Tested
              </div>
            </div>

            <div className="rounded-2xl border border-slate-800 bg-slate-900 overflow-hidden shadow-xl">
              <div className="overflow-x-auto">
                <table className="w-full text-left border-collapse text-sm">
                  <thead>
                    <tr className="border-b border-slate-800 bg-slate-950/60 text-slate-400">
                      <th className="p-4 font-semibold">ID</th>
                      <th className="p-4 font-semibold">Requirement</th>
                      <th className="p-4 font-semibold">Status</th>
                      <th className="p-4 font-semibold">Test Name</th>
                    </tr>
                  </thead>
                  <tbody className="divide-y divide-slate-800 text-slate-300">
                    {[
                      { id: "P1", req: "Direct chat (DM) & Playground run full AgentRuntime with live tool execution", status: "DONE", test: "Phase1AgentRuntimeTest" },
                      { id: "P7", req: "Termux execution returns real stdout, stderr, exit code via sidecar", status: "DONE", test: "Phase2ExecutionAndToolsContractTest" },
                      { id: "P10", req: "Tiered SafetyPolicy (Careful / Auto / Full-trust) + inline approval cards", status: "DONE", test: "Phase2ExecutionAndToolsContractTest" },
                      { id: "P12", req: "ContextManager offloads >4k token results & compacts at >=70%", status: "DONE", test: "Phase4ContextManagerTest" },
                      { id: "T13", req: "Parallel subagent delegation with agent_type and depth/fan-out caps", status: "DONE", test: "Phase6RolesDelegationParityTest" },
                      { id: "T17", req: "Reusable SKILL.md playbooks management with verified-run guard", status: "DONE", test: "Phase6RolesDelegationParityTest" },
                      { id: "T22", req: "MCP client (HTTP/SSE in app, stdio via Termux sidecar)", status: "DONE", test: "Phase5BrowserSearchMediaContractTest" },
                      { id: "R06", req: "Room schema chain 1->2->3->4->5 verified with exported json & migration tests", status: "DONE", test: "AppDatabaseMigrationTest" },
                    ].map((row, idx) => (
                      <tr key={idx} className="hover:bg-slate-800/40 transition-colors">
                        <td className="p-4 font-mono text-indigo-400 font-semibold">{row.id}</td>
                        <td className="p-4 text-slate-200">{row.req}</td>
                        <td className="p-4">
                          <span className="px-2.5 py-1 rounded-full text-xs font-medium bg-emerald-500/10 border border-emerald-500/25 text-emerald-400">
                            {row.status}
                          </span>
                        </td>
                        <td className="p-4 font-mono text-xs text-slate-400">{row.test}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </div>
          </div>
        )}

        {activeTab === 'architecture' && (
          <div className="space-y-6">
            <div>
              <h3 className="text-2xl font-bold text-white">System Architecture &amp; Tool Parity</h3>
              <p className="text-sm text-slate-400">Modular Android clean architecture with Koin dependency injection and Room persistence.</p>
            </div>

            <div className="grid grid-cols-1 md:grid-cols-2 gap-6">
              <div className="p-6 rounded-2xl bg-slate-900 border border-slate-800 space-y-4">
                <h4 className="text-lg font-bold text-white flex items-center space-x-2">
                  <Cpu className="w-5 h-5 text-indigo-400" />
                  <span>Execution Backends</span>
                </h4>
                <ul className="space-y-2 text-sm text-slate-300">
                  <li className="flex items-center space-x-2">
                    <CheckCircle2 className="w-4 h-4 text-emerald-400" />
                    <span>Internal Sandbox (ProcessBuilder + stream drainers)</span>
                  </li>
                  <li className="flex items-center space-x-2">
                    <CheckCircle2 className="w-4 h-4 text-emerald-400" />
                    <span>Termux HTTP Sidecar (Python agent server)</span>
                  </li>
                  <li className="flex items-center space-x-2">
                    <CheckCircle2 className="w-4 h-4 text-emerald-400" />
                    <span>Remote Bridge (Modal, Daytona, Docker API)</span>
                  </li>
                </ul>
              </div>

              <div className="p-6 rounded-2xl bg-slate-900 border border-slate-800 space-y-4">
                <h4 className="text-lg font-bold text-white flex items-center space-x-2">
                  <ShieldCheck className="w-5 h-5 text-emerald-400" />
                  <span>Safety &amp; Compliance</span>
                </h4>
                <ul className="space-y-2 text-sm text-slate-300">
                  <li className="flex items-center space-x-2">
                    <CheckCircle2 className="w-4 h-4 text-emerald-400" />
                    <span>HookEngine (PreToolUse, PostToolUse, Stop gates)</span>
                  </li>
                  <li className="flex items-center space-x-2">
                    <CheckCircle2 className="w-4 h-4 text-emerald-400" />
                    <span>ThreatScanner (Prohibits destructive rm -rf and token leaks)</span>
                  </li>
                  <li className="flex items-center space-x-2">
                    <CheckCircle2 className="w-4 h-4 text-emerald-400" />
                    <span>Role-Scoped Tool Catalogs (Least-privilege isolation)</span>
                  </li>
                </ul>
              </div>
            </div>
          </div>
        )}

        {activeTab === 'docs' && (
          <div className="space-y-6">
            <div>
              <h3 className="text-2xl font-bold text-white">Documentation &amp; Guides</h3>
              <p className="text-sm text-slate-400">Quick references for setting up Termux sidecar, BYOK API keys, and building from source.</p>
            </div>

            <div className="grid grid-cols-1 md:grid-cols-3 gap-6">
              {[
                { title: "README.md", desc: "General architecture and setup instructions.", link: "#" },
                { title: "HERMES_ARCHITECTURE.md", desc: "In-depth overview of Hermes v5 agent protocols.", link: "#" },
                { title: "INTEGRATION_PLAN.md", desc: "Step-by-step feature parity implementation roadmap.", link: "#" }
              ].map((doc, idx) => (
                <div key={idx} className="p-6 rounded-2xl bg-slate-900 border border-slate-800 hover:border-indigo-500/50 transition-all space-y-3">
                  <FileText className="w-8 h-8 text-indigo-400" />
                  <h4 className="text-lg font-bold text-white">{doc.title}</h4>
                  <p className="text-sm text-slate-400">{doc.desc}</p>
                </div>
              ))}
            </div>
          </div>
        )}
      </main>

      {/* Footer */}
      <footer className="border-t border-slate-800 bg-slate-900/50 py-6 text-center text-xs text-slate-500">
        <p>AI Company v5 • Built with Android Kotlin, Jetpack Compose, and Claude Code + Hermes Agent Parity.</p>
      </footer>
    </div>
  );
}
