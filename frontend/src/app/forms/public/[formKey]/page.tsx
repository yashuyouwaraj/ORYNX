import PublicFormView from "@/components/forms/PublicFormView";

interface PublicFormPageProps {
  params: Promise<{ formKey: string }>;
}

export default async function PublicFormPage({ params }: PublicFormPageProps) {
  const { formKey } = await params;
  return <PublicFormView formKey={formKey} />;
}
