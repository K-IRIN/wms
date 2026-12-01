import { createApp } from 'vue'
import { createPinia } from 'pinia'
import ElementPlus from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import 'element-plus/dist/index.css'
import './styles/index.css'
import * as ElementPlusIconsVue from '@element-plus/icons-vue'

import App from './App.vue'
import router from './router'

const app = createApp(App)

// 接口错误（4xx/5xx）已由 utils/request.js 统一弹提示，这里阻止其继续冒泡成
// “Unhandled error during execution of component event handler” 刷屏；
// 业务逻辑仍可自行 catch 做局部处理。
window.addEventListener('unhandledrejection', (event) => {
  const reason = event.reason
  if (reason && (reason.isAxiosError || reason.name === 'AxiosError')) {
    event.preventDefault()
  }
})

// 全局注册 Element Plus 图标
for (const [key, component] of Object.entries(ElementPlusIconsVue)) {
  app.component(key, component)
}

app.use(createPinia())
app.use(router)
app.use(ElementPlus, { locale: zhCn })
app.mount('#app')
