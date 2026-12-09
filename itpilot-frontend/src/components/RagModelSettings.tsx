import { Alert, Button, Checkbox, Form, Input, InputNumber, Space } from 'antd';
import { useEffect, useState } from 'react';
import { getRagModel, saveRagModel, testRagModel, type RagModelForm, type RagModelKind, type RagModelView } from '../services/knowledge';
import { errorMessage } from '../services/api';

export default function RagModelSettings({ kind }: { kind: RagModelKind }) {
  const [form] = Form.useForm<RagModelForm>();
  const [settings, setSettings] = useState<RagModelView>();
  const [busy, setBusy] = useState<'save' | 'test'>();
  const [notice, setNotice] = useState<{ type: 'success' | 'error'; text: string }>();
  const embedding = kind === 'embedding';

  useEffect(() => {
    let current = true;
    void getRagModel(kind).then(value => {
      if (current) { setSettings(value); form.setFieldsValue(value); }
    }).catch(error => { if (current) setNotice({ type: 'error', text: errorMessage(error) }); });
    return () => { current = false; };
  }, [kind, form]);

  async function save(values: RagModelForm) {
    setBusy('save');
    setNotice(undefined);
    try {
      const updated = await saveRagModel(kind, values);
      setSettings(updated);
      form.setFieldsValue({ ...updated, apiKey: '', rebuild: false });
      setNotice({ type: 'success', text: '已保存模型配置' });
    } catch (error) {
      setNotice({ type: 'error', text: errorMessage(error) });
    } finally { setBusy(undefined); }
  }

  async function test() {
    setBusy('test');
    setNotice(undefined);
    try {
      const result = await testRagModel(kind);
      setNotice({ type: 'success', text: embedding ? '向量维度验证通过 · ' + result.dimensions + '维' : '重排序服务已返回评分' });
    } catch (error) {
      setNotice({ type: 'error', text: errorMessage(error) });
    } finally { setBusy(undefined); }
  }

  return <>
    {notice && <Alert type={notice.type} title={notice.text} showIcon />}
    <Form form={form} layout="vertical" disabled={!settings || Boolean(busy)} onFinish={save}>
      <Form.Item label="API Base URL" name="baseUrl" rules={[{ required: true }]}>
        <Input maxLength={512} placeholder={embedding ? 'https://api.openai.com/v1' : 'https://api.jina.ai/v1'} />
      </Form.Item>
      <Form.Item label="API Key" name="apiKey" extra={settings?.keyConfigured
        ? '已保存密钥。同一地址留空沿用。' : '请使用这个模型供应商签发的密钥。'}>
        <Input.Password visibilityToggle={false} autoComplete="new-password" maxLength={4096}
          disabled={!settings?.keyStorageEnabled} />
      </Form.Item>
      <Form.Item label={embedding ? 'Embedding模型名称' : 'Rerank模型名称'} name="model" rules={[{ required: true }]}>
        <Input maxLength={160} />
      </Form.Item>
      {embedding && <>
        <div className="model-parameters">
          <Form.Item label="输出维度" name="dimensions" rules={[{ required: true }]}><InputNumber min={1} max={4096} precision={0} /></Form.Item>
          <Form.Item label="批处理大小" name="batchSize" rules={[{ required: true }]}><InputNumber min={1} max={64} precision={0} /></Form.Item>
        </div>
        {settings?.hasDocuments && <Form.Item name="rebuild" valuePropName="checked">
          <Checkbox>切换Embedding地址、模型或维度时，重新索引已有文档</Checkbox>
        </Form.Item>}
      </>}
      <Space wrap>
        <Button type="primary" htmlType="submit" loading={busy === 'save'}>保存配置</Button>
        <Button disabled={!settings?.configured} loading={busy === 'test'} onClick={() => void test()}>测试已保存的配置</Button>
      </Space>
    </Form>
  </>;
}
