# Diagrams

This folder keeps only maintained PlantUML source diagrams.

Recommended canonical diagrams:

- `Architecture-Diagram.pu`: high-level app layers and Firebase services
- `ER-Diagram.pu`: current Firestore collections and relationships
- `Sequence-Diagram.pu`: event creation, join request, and approval flow
- `Data-Flow-Diagram.pu`: photo upload flow
- `Deployment-Diagram.pu`: Android app and Firebase deployment shape

Generated PNG/SVG/JPEG exports are ignored. Regenerate them locally from the `.pu` files when needed for presentations or reports.

Review these diagrams whenever repository flows, Firebase rules, or Firestore schema change. Diagrams that no longer match code should be updated or deleted rather than kept as historical records.
