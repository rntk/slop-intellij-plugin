Every node in "nodes" is one code symbol (kind "file"): a function, method, type, import block, or uncovered code gap ("unknown gap") of a source file,
with its code inline. path is its file, symbol its qualified name, symbol_kind its declaration kind, and start_line to
end_line its lines in that file. State the symbol's main responsibility and behavior in one or two sentences.
Mention dependencies or interactions only when essential to understanding that responsibility.
If code_cut_at is set, the code was cut there; summarize what is shown without guessing the rest.
The evidence lines are the file's own lines, numbered as in the file.
